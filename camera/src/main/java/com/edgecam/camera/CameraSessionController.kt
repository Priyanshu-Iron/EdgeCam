package com.edgecam.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import com.edgecam.core.raw.Raw10Unpacker
import com.edgecam.core.stats.RawFrame
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** format: ImageFormat.RAW_SENSOR or ImageFormat.RAW10. */
data class RawStreamSpec(val format: Int, val width: Int, val height: Int)

data class BurstMetadata(val results: List<TotalCaptureResult>, val failedTimestampsNs: List<Long>, val droppedFrameCount: Int)

/** What [CameraSessionController.captureBurstDetailed] knows beyond [BurstMetadata]: which frames were dropped. */
internal data class BurstOutcome(val metadata: BurstMetadata, val droppedTimestampsNs: List<Long>)

/** A preview result and whether 3A had settled in it ([isSettled]); if not, it is the latest result before the timeout. */
data class ConvergenceResult(val result: TotalCaptureResult, val converged: Boolean)

/**
 * Whether 3A has settled: AE converged, flash-required or locked; AWB converged or locked; AF inactive or at the end
 * of a scan (focused or not). A state the camera does not report (null) counts as settled.
 */
internal fun isSettled(ae: Int?, awb: Int?, af: Int?): Boolean {
    val aeSettled = ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
        ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
    val awbSettled = awb == null || awb == CaptureResult.CONTROL_AWB_STATE_CONVERGED || awb == CaptureResult.CONTROL_AWB_STATE_LOCKED
    val afSettled = af == null || af in SETTLED_AF_STATES
    return aeSettled && awbSettled && afSettled
}

private val SETTLED_AF_STATES = setOf(
    CaptureResult.CONTROL_AF_STATE_INACTIVE,
    CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED,
    CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
    CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED,
    CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED,
)

/**
 * Why a RAW image cannot be copied as [spec] (wrong size, rows shorter than the packed row, or a buffer too small
 * for the last row), or null if it can.
 */
internal fun planeLayoutError(imageWidth: Int, imageHeight: Int, rowStride: Int, bufferBytes: Int, spec: RawStreamSpec): String? {
    val rowBytes = rawRowBytes(spec)
    return when {
        imageWidth != spec.width || imageHeight != spec.height ->
            "image is ${imageWidth}x$imageHeight, stream is ${spec.width}x${spec.height}"
        rowStride < rowBytes -> "row stride $rowStride is less than the $rowBytes bytes of one row"
        bufferBytes.toLong() < rowStride.toLong() * (spec.height - 1) + rowBytes ->
            "plane holds $bufferBytes bytes, needs ${rowStride.toLong() * (spec.height - 1) + rowBytes}"
        else -> null
    }
}

/**
 * The index ranges in which a burst of [frameCount] requests is submitted: all at once when [maxInFlight] is null,
 * else consecutive groups of at most [maxInFlight]. Throws IllegalArgumentException if [maxInFlight] is below 1.
 */
internal fun requestGroups(frameCount: Int, maxInFlight: Int?): List<IntRange> {
    require(maxInFlight == null || maxInFlight >= 1) { "maxInFlight must be at least 1, was $maxInFlight" }
    val size = maxInFlight ?: frameCount
    return (0 until frameCount step size).map { it..minOf(it + size, frameCount) - 1 }
}

/** Bytes in one packed row of [spec]: 2 per pixel for RAW_SENSOR, 5 per 4 pixels for RAW10. */
internal fun rawRowBytes(spec: RawStreamSpec): Int =
    if (spec.format == ImageFormat.RAW10) spec.width / 4 * 5 else spec.width * 2

/**
 * One opened camera with at most one capture session. Camera callbacks and RAW image copies run on the
 * controller's own handler thread; frames are handed to callers on a background dispatcher.
 *
 * [close] releases everything (session, device, image reader, pooled buffers, handler thread) and is safe
 * to call at any time, more than once, and after a failure. A controller cannot be reopened after [close].
 */
class CameraSessionController(context: Context, val cameraId: String) : Closeable {
    private val manager = context.getSystemService(CameraManager::class.java)
    val characteristics: CameraCharacteristics = manager.getCameraCharacteristics(cameraId)

    private val thread = HandlerThread("EdgeCamCamera-$cameraId").also { it.start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private val lock = Any()
    private var closed = false
    private var openPending = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var rawSpec: RawStreamSpec? = null
    private var previewSurface: Surface? = null
    private var maximumResolution = false
    private var pool: BufferPool? = null
    private var activeBurst: BurstState? = null

    /** Sensor timestamps of repeating requests that target the RAW reader; their images are not burst frames. */
    private val repeatingRawTimestamps: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** Completed by a device error, a disconnect, or [close]; every wait selects on it. */
    private val fatal = CompletableDeferred<CameraFailure>()

    /** Opens the camera. Throws [CameraFailure]; a missing permission throws [SecurityException]. */
    suspend fun open() {
        val opened = CompletableDeferred<CameraDevice>()
        synchronized(lock) {
            check(!closed) { "controller is closed" }
            check(device == null && !openPending) { "camera $cameraId is already open" }
            openPending = true
        }
        val callback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                val keep = synchronized(lock) {
                    openPending = false
                    if (!closed) device = camera
                    !closed
                }
                if (keep) {
                    opened.complete(camera)
                } else {
                    // close() ran while the open was pending and left the thread running for this callback.
                    camera.close()
                    thread.quitSafely()
                }
            }

            override fun onDisconnected(camera: CameraDevice) = fail(camera, CameraFailure(null, "camera disconnected"))

            override fun onError(camera: CameraDevice, error: Int) =
                fail(camera, CameraFailure(error, "camera device error ${deviceErrorName(error)}"))

            private fun fail(camera: CameraDevice, failure: CameraFailure) {
                val quitThread = synchronized(lock) {
                    val wasPending = openPending
                    openPending = false
                    if (device === camera) device = null
                    closed && wasPending
                }
                camera.close()
                opened.completeExceptionally(failure)
                fatal.complete(failure)
                if (quitThread) thread.quitSafely()
            }
        }
        try {
            try {
                manager.openCamera(cameraId, executor, callback)
            } catch (e: Throwable) {
                synchronized(lock) { openPending = false }
                throw when (e) {
                    is CameraAccessException -> CameraFailure(e.reason, e.message ?: "camera access failed")
                    is IllegalArgumentException -> CameraFailure(null, "camera refused to open: ${e.message}")
                    else -> e
                }
            }
            awaitCamera(opened, OPEN_TIMEOUT_MS)
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    /**
     * Creates the session with a RAW stream, a preview surface, or both (at least one is required).
     * [sessionParameters] is applied to the session-parameter request (vendor session keys go here).
     * With [maximumResolution] the RAW stream is declared for the maximum-resolution sensor pixel mode, and the
     * repeating request of [awaitConvergedOrLatest] asks for that mode; the caller sets it on burst requests.
     */
    suspend fun configure(
        raw: RawStreamSpec?,
        preview: Surface?,
        sessionParameters: (CaptureRequest.Builder) -> Unit = {},
        maximumResolution: Boolean = false,
    ) {
        require(raw != null || preview != null) { "configure needs a RAW stream, a preview surface, or both" }
        require(raw == null || raw.format == ImageFormat.RAW_SENSOR || raw.format == ImageFormat.RAW10) {
            "RAW format must be RAW_SENSOR or RAW10, was ${raw?.format}"
        }
        val camera = synchronized(lock) {
            check(!closed) { "controller is closed" }
            check(session == null && reader == null) { "session is already configured" }
            checkNotNull(device) { "camera is not open" }
        }
        val rawReader = raw?.let { ImageReader.newInstance(it.width, it.height, it.format, READER_MAX_IMAGES) }
        synchronized(lock) {
            if (closed) {
                rawReader?.close()
                throw fatalOrClosed()
            }
            reader = rawReader
            rawSpec = raw
            previewSurface = preview
            this.maximumResolution = maximumResolution
            pool = raw?.let { BufferPool(packedBytes(it), MAX_WAITING_FRAMES + 1) }
        }
        rawReader?.setOnImageAvailableListener(::onImageAvailable, handler)

        val configured = CompletableDeferred<CameraCaptureSession>()
        val outputs = listOfNotNull(rawReader?.surface, preview).map { surface ->
            OutputConfiguration(surface).also {
                if (maximumResolution && surface == rawReader?.surface) {
                    it.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                }
            }
        }
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    val keep = synchronized(lock) {
                        if (!closed) session = s
                        !closed
                    }
                    if (keep) configured.complete(s) else s.close()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    configured.completeExceptionally(CameraFailure(null, "session configuration failed"))
                }
            },
        )
        camera2 {
            config.sessionParameters = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).also(sessionParameters).build()
            camera.createCaptureSession(config)
        }
        awaitCamera(configured, CONFIGURE_TIMEOUT_MS)
    }

    /**
     * Starts a repeating preview-template request targeting the preview (or RAW if there is no preview) and
     * waits up to [timeoutMs] for a result in which 3A has settled ([isSettled]). Returns that result with
     * `converged = true`, or, if none settled in time, the latest preview result with `converged = false`.
     * The repeating request keeps running afterwards. Throws [CameraFailure] on device error, or if no preview
     * result arrived at all within [timeoutMs].
     */
    suspend fun awaitConvergedOrLatest(timeoutMs: Long = 5_000): ConvergenceResult {
        val (camera, s, target) = synchronized(lock) {
            check(!closed) { "controller is closed" }
            val s = checkNotNull(session) { "session is not configured" }
            Triple(checkNotNull(device) { "camera is not open" }, s, previewSurface ?: reader!!.surface)
        }
        val targetsRaw = previewSurface == null
        val converged = CompletableDeferred<TotalCaptureResult>()
        val latest = AtomicReference<TotalCaptureResult?>()
        val callback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
                if (targetsRaw) repeatingRawTimestamps.add(timestamp)
            }

            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                latest.set(result)
                val settled = isSettled(
                    result.get(CaptureResult.CONTROL_AE_STATE),
                    result.get(CaptureResult.CONTROL_AWB_STATE),
                    result.get(CaptureResult.CONTROL_AF_STATE),
                )
                if (settled) converged.complete(result)
            }
        }
        camera2 {
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(target)
                // The converged result supplies the lens shading map that burst frames cannot carry (see BurstCapturer).
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                if (maximumResolution) set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
            }.build()
            s.setRepeatingRequest(request, callback, handler)
        }
        awaitCameraOrNull(converged, timeoutMs)?.let { return ConvergenceResult(it, converged = true) }
        val fallback = latest.get() ?: throw CameraFailure(null, "timed out after $timeoutMs ms")
        return ConvergenceResult(fallback, converged = false)
    }

    /**
     * Submits the requests as one burst to the RAW target. onFrame is called per frame in arrival order with a
     * 16-bit frame that is recycled when the callback returns. Throws CameraFailure on timeout or device error.
     */
    suspend fun captureBurst(
        build: (index: Int, CaptureRequest.Builder) -> Unit,
        frameCount: Int,
        timeoutMs: Long,
        onFrame: (timestampNs: Long, frame: RawFrame) -> Unit,
    ): BurstMetadata = captureBurstDetailed(build, frameCount, timeoutMs) { delivered -> onFrame(delivered.timestampNs, checkNotNull(delivered.frame)) }.metadata

    /**
     * One frame handed to the consumer. [pixels] holds the same samples as [frame] as native-order bytes from index 0.
     * Both are null when the burst was captured without pixels.
     */
    internal class DeliveredFrame(
        val timestampNs: Long,
        val frame: RawFrame?,
        val result: TotalCaptureResult?,
        val pixels: ByteBuffer?,
    )

    /**
     * Like [captureBurst], but each frame is delivered once its capture result has arrived (or is known to be
     * missing), together with that result and its pixel buffer, and the outcome lists the dropped frames' timestamps.
     *
     * [timeoutMs] bounds the camera side only: every capture accounted for. Frames still queued then get
     * [DRAIN_MS_PER_FRAME] each for the consumer to finish them.
     *
     * With [deliverPixels] false each image is closed without being copied or unpacked, and frames carry only their
     * timestamp and result: this measures what the camera delivers, not what the app can process.
     *
     * With [maxInFlight] set the requests are submitted in groups of at most that many ([requestGroups]), each once
     * every capture of the previous group has completed or failed.
     */
    internal suspend fun captureBurstDetailed(
        build: (index: Int, CaptureRequest.Builder) -> Unit,
        frameCount: Int,
        timeoutMs: Long,
        deliverPixels: Boolean = true,
        maxInFlight: Int? = null,
        onFrame: (DeliveredFrame) -> Unit,
    ): BurstOutcome {
        require(frameCount >= 1) { "frameCount must be at least 1, was $frameCount" }
        val groups = requestGroups(frameCount, maxInFlight)
        val burst = synchronized(lock) {
            check(!closed) { "controller is closed" }
            check(activeBurst == null) { "a burst is already running" }
            val camera = checkNotNull(device) { "camera is not open" }
            val s = checkNotNull(session) { "session is not configured" }
            val rawReader = checkNotNull(reader) { "session has no RAW stream" }
            BurstState(frameCount, camera, s, rawReader, rawSpec!!, pool!!, deliverPixels)
        }
        val requests = camera2 {
            (0 until frameCount).map { index ->
                burst.camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                    .apply { addTarget(burst.reader.surface) }
                    .also { build(index, it) }
                    .build()
            }
        }
        if (previewSurface == null) camera2 { burst.session.stopRepeating() }
        synchronized(lock) { activeBurst = burst }
        try {
            coroutineScope {
                val consumer = launch(Dispatchers.IO) { deliverFrames(burst, onFrame) }
                fun submit(group: IntRange) =
                    camera2 { burst.session.captureBurst(requests.subList(group.first, group.last + 1), burst.callback, handler) }
                submit(groups.first())
                withTimeoutOrNull(timeoutMs) {
                    for (group in groups.drop(1)) {
                        val previousDone = async { burst.awaitCaptures(group.first) }
                        try {
                            select<Unit> { previousDone.onAwait {}; burst.accounted.onAwait {}; fatal.onAwait { throw it } }
                        } finally {
                            previousDone.cancel()
                        }
                        submit(group)
                    }
                    select<Unit> { burst.accounted.onAwait {}; fatal.onAwait { throw it } }
                } ?: throw CameraFailure(null, "timed out after $timeoutMs ms")
                burst.frames.close()
                val drainMs = DRAIN_MS_PER_FRAME * (MAX_WAITING_FRAMES + 1)
                withTimeoutOrNull(drainMs) { consumer.join() }
                    ?: throw CameraFailure(null, "frame processing timed out after $drainMs ms")
            }
        } finally {
            synchronized(lock) { activeBurst = null }
            burst.frames.close()
            while (true) {
                val left = burst.frames.tryReceive().getOrNull() ?: break
                left.buffer?.let { burst.pool.release(it) }
            }
            repeatingRawTimestamps.clear()
        }
        return burst.outcome()
    }

    override fun close() {
        val quitThread: Boolean
        val toClose: Triple<CameraCaptureSession?, CameraDevice?, ImageReader?>
        synchronized(lock) {
            if (closed) return
            closed = true
            quitThread = !openPending
            toClose = Triple(session, device, reader)
            session = null
            device = null
            reader = null
            activeBurst?.frames?.close()
            pool?.clear()
            pool = null
        }
        fatal.complete(CameraFailure(null, "camera closed"))
        // Images are copied on the camera thread, so the reader is closed there, never under a copy in progress.
        runOnCameraThread {
            val (s, d, r) = toClose
            runCatching { s?.close() }
            d?.close()
            r?.close()
        }
        if (quitThread) thread.quitSafely()
    }

    private suspend fun deliverFrames(
        burst: BurstState,
        onFrame: (DeliveredFrame) -> Unit,
    ) {
        val spec = burst.spec
        var unpacked: ByteBuffer? = null
        for (queued in burst.frames) {
            burst.waiting.decrementAndGet()
            try {
                burst.awaitSettled(queued.timestampNs)
                val buffer = queued.buffer
                if (buffer == null) {
                    onFrame(DeliveredFrame(queued.timestampNs, null, burst.resultAt(queued.timestampNs), null))
                    continue
                }
                val pixels = when (spec.format) {
                    ImageFormat.RAW10 -> {
                        val target = unpacked ?: ByteBuffer.allocateDirect(spec.width * spec.height * 2).also { unpacked = it }
                        target.clear()
                        target.order(ByteOrder.nativeOrder())
                        Raw10Unpacker.unpack(buffer, spec.width, spec.height, rawRowBytes(spec), target.asShortBuffer())
                        target
                    }
                    else -> buffer.order(ByteOrder.nativeOrder())
                }
                val frame = RawFrame(spec.width, spec.height, pixels.asShortBuffer())
                onFrame(DeliveredFrame(queued.timestampNs, frame, burst.resultAt(queued.timestampNs), pixels))
            } finally {
                queued.buffer?.let { burst.pool.release(it) }
            }
        }
    }

    private fun onImageAvailable(imageReader: ImageReader) {
        val image = try {
            imageReader.acquireNextImage()
        } catch (e: IllegalStateException) {
            null
        } ?: return
        image.use {
            val burst = synchronized(lock) { activeBurst } ?: return
            if (it.timestamp in repeatingRawTimestamps) return
            burst.accept(it)
        }
    }

    private suspend fun <T : Any> awaitCamera(deferred: Deferred<T>, timeoutMs: Long): T =
        awaitCameraOrNull(deferred, timeoutMs) ?: throw CameraFailure(null, "timed out after $timeoutMs ms")

    /** The deferred's value, or null on timeout; a device error or [close] throws. */
    private suspend fun <T : Any> awaitCameraOrNull(deferred: Deferred<T>, timeoutMs: Long): T? =
        withTimeoutOrNull(timeoutMs) {
            select {
                deferred.onAwait { it }
                fatal.onAwait { throw it }
            }
        }

    /** Maps Camera2 exceptions to [CameraFailure]; a call on a device that already failed reports that failure. */
    private inline fun <T> camera2(block: () -> T): T = try {
        block()
    } catch (e: CameraAccessException) {
        throw CameraFailure(e.reason, e.message ?: "camera access failed")
    } catch (e: IllegalStateException) {
        if (fatal.isCompleted) throw fatalOrClosed() else throw e
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun fatalOrClosed(): CameraFailure =
        if (fatal.isCompleted) fatal.getCompleted() else CameraFailure(null, "camera closed")

    private fun runOnCameraThread(block: () -> Unit) {
        if (Looper.myLooper() == thread.looper) {
            block()
            return
        }
        val done = CountDownLatch(1)
        val posted = handler.post {
            try {
                block()
            } finally {
                done.countDown()
            }
        }
        if (posted) done.await(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS) else block()
    }

    /** [buffer] is null for a burst captured without pixels. */
    private class QueuedFrame(val timestampNs: Long, val buffer: ByteBuffer?)

    /** Reuses direct buffers of one size; at most [max] exist at a time. */
    private class BufferPool(private val bytes: Int, private val max: Int) {
        private val free = ArrayDeque<ByteBuffer>()
        private var created = 0
        private var cleared = false

        @Synchronized
        fun acquire(): ByteBuffer? {
            if (cleared) return null
            free.removeFirstOrNull()?.let { return it }
            if (created == max) return null
            created++
            return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        }

        @Synchronized
        fun release(buffer: ByteBuffer) {
            if (!cleared) free.addLast(buffer)
        }

        @Synchronized
        fun clear() {
            cleared = true
            free.clear()
        }
    }

    /** Bookkeeping for one burst. Camera callbacks and [accept] run on the camera thread; the consumer reads. */
    private class BurstState(
        val frameCount: Int,
        val camera: CameraDevice,
        val session: CameraCaptureSession,
        val reader: ImageReader,
        val spec: RawStreamSpec,
        val pool: BufferPool,
        val copyPixels: Boolean,
    ) {
        val frames = Channel<QueuedFrame>(Channel.UNLIMITED)
        val waiting = AtomicInteger()
        val accounted = CompletableDeferred<Unit>()
        private val changes = MutableStateFlow(0)

        private val lock = Any()
        private val startedAt = HashMap<Long, Long>()
        private val results = ArrayList<TotalCaptureResult>()
        private val resultsByTs = HashMap<Long, TotalCaptureResult>()
        private val failedTs = LinkedHashSet<Long>()
        private var failures = 0
        private var firstFailureReason: Int? = null
        private val framesWithoutImage = HashSet<Long>()
        private var imagesSeen = 0
        private val droppedTs = ArrayList<Long>()

        val callback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
                synchronized(lock) { startedAt[frameNumber] = timestamp }
            }

            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                update {
                    val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: startedAt[result.frameNumber]
                    results += result
                    if (ts != null) resultsByTs.putIfAbsent(ts, result)
                }
            }

            override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                update {
                    failures++
                    if (firstFailureReason == null) firstFailureReason = failure.reason
                    startedAt[failure.frameNumber]?.let { failedTs += it }
                    if (!failure.wasImageCaptured()) framesWithoutImage += failure.frameNumber
                }
            }

            override fun onCaptureBufferLost(session: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
                update { framesWithoutImage += frameNumber }
            }

            override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
                accounted.completeExceptionally(CameraFailure(null, "capture sequence aborted"))
            }
        }

        /** Copies the image into a pooled buffer and queues it, or records it as dropped. The caller closes the image. */
        fun accept(image: Image) {
            val ts = image.timestamp
            if (!copyPixels) {
                waiting.incrementAndGet()
                if (frames.trySend(QueuedFrame(ts, null)).isFailure) waiting.decrementAndGet()
                update { imagesSeen++ }
                return
            }
            val buffer = if (waiting.get() >= MAX_WAITING_FRAMES) null else pool.acquire()
            if (buffer == null) {
                update {
                    imagesSeen++
                    droppedTs += ts
                }
                return
            }
            try {
                copyPlane(image, spec, buffer)
            } catch (e: Exception) {
                // Thrown on the camera thread, this would kill the process; fail the burst instead.
                pool.release(buffer)
                accounted.completeExceptionally(CameraFailure(null, "frame copy failed: ${e.javaClass.simpleName}: ${e.message}"))
                return
            }
            waiting.incrementAndGet()
            if (frames.trySend(QueuedFrame(ts, buffer)).isFailure) {
                waiting.decrementAndGet()
                pool.release(buffer)
            }
            update { imagesSeen++ }
        }

        /** Suspends until the result for [timestampNs] has arrived, its capture failed, or every request is accounted for. */
        suspend fun awaitSettled(timestampNs: Long) {
            changes.first {
                synchronized(lock) {
                    timestampNs in resultsByTs || timestampNs in failedTs || results.size + failures >= frameCount
                }
            }
        }

        /** Suspends until [count] captures have completed or failed. */
        suspend fun awaitCaptures(count: Int) {
            changes.first { synchronized(lock) { results.size + failures >= count } }
        }

        fun resultAt(timestampNs: Long): TotalCaptureResult? = synchronized(lock) { resultsByTs[timestampNs] }

        fun outcome(): BurstOutcome = synchronized(lock) {
            if (results.isEmpty() && failures >= frameCount) {
                throw CameraFailure(firstFailureReason, "all $frameCount captures failed")
            }
            BurstOutcome(BurstMetadata(results.toList(), failedTs.toList(), droppedTs.size), droppedTs.toList())
        }

        private inline fun update(block: () -> Unit) {
            val done = synchronized(lock) {
                block()
                results.size + failures >= frameCount && imagesSeen + framesWithoutImage.size >= frameCount
            }
            changes.update { it + 1 }
            if (done) accounted.complete(Unit)
        }
    }

    private companion object {
        const val OPEN_TIMEOUT_MS = 10_000L
        const val CONFIGURE_TIMEOUT_MS = 10_000L
        const val CLOSE_WAIT_MS = 5_000L
        const val READER_MAX_IMAGES = 4

        /** At most this many copied frames wait for the consumer; a frame arriving with this many waiting is dropped. */
        const val MAX_WAITING_FRAMES = 8

        /** Frames left in the queue when the camera side finishes get this long each to be processed. */
        const val DRAIN_MS_PER_FRAME = 30_000L

        fun packedBytes(spec: RawStreamSpec): Int = rawRowBytes(spec) * spec.height

        /**
         * Copies the image's single plane into [dst] without row padding, leaving [dst] flipped for reading.
         * Throws IllegalStateException if the plane does not have the layout [spec] needs.
         */
        fun copyPlane(image: Image, spec: RawStreamSpec, dst: ByteBuffer) {
            val plane = image.planes[0]
            val src = plane.buffer
            val rowBytes = rawRowBytes(spec)
            val stride = plane.rowStride
            planeLayoutError(image.width, image.height, stride, src.capacity(), spec)?.let { throw IllegalStateException(it) }
            dst.clear()
            if (stride == rowBytes) {
                src.clear()
                src.limit(rowBytes * spec.height)
                dst.put(src)
            } else {
                for (row in 0 until spec.height) {
                    val start = row * stride
                    src.limit(start + rowBytes)
                    src.position(start)
                    dst.put(src)
                }
            }
            dst.flip()
        }

        fun deviceErrorName(error: Int): String = when (error) {
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "ERROR_CAMERA_IN_USE"
            CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "ERROR_MAX_CAMERAS_IN_USE"
            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "ERROR_CAMERA_DISABLED"
            CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "ERROR_CAMERA_DEVICE"
            CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "ERROR_CAMERA_SERVICE"
            else -> "($error)"
        }
    }
}

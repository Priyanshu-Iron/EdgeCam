package com.edgecam.camera.hdr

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
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import com.edgecam.camera.CameraFailure
import com.edgecam.core.hdr.HdrPlan
import com.edgecam.core.hdr.PreviewSize
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred

/**
 * The ZSL Camera2 session (spec 6.2, decision D6): the camera on its own handler thread, a preview surface and a
 * RAW_SENSOR ImageReader (maxImages 4) at [rawSize]. The repeating request targets both; the long-frame request
 * targets the RAW reader only and is tagged with [LongTag]. Requests carry exactly [ZslRequests]' controls (never
 * LENS_OPTICAL_STABILIZATION_MODE), plus the AF region after [focusAt].
 *
 * Every repeating request is built and submitted on the camera thread from [currentPlan] read at that moment
 * ([RepeatingUpdater]), so concurrent plan changes and focus taps always end on the newest plan.
 *
 * [Listener] calls run on the camera thread; an image is closed when [Listener.onImage] returns.
 * [close] is safe at any time and more than once.
 */
internal class ZslSession(
    context: Context,
    val cameraId: String,
    private val characteristics: CameraCharacteristics,
    private val rawSize: Size,
    private val boostSupported: Boolean,
    private val currentPlan: () -> HdrPlan,
    private val listener: Listener,
) : Closeable {
    interface Listener {
        fun onImage(image: Image)
        fun onResult(result: TotalCaptureResult, timestampNs: Long, longId: Long?)

        /** The image of this capture must not be kept (capture failed, buffer lost, or a result without its timestamp). */
        fun onFailed(timestampNs: Long)
        fun onFatal(failure: CameraFailure)
    }

    /** The tag of a long-frame request. */
    class LongTag(val id: Long)

    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("EdgeCamZsl-$cameraId").also { it.start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private val lock = Any()
    /** open's waits: bounded, and released by [close] (T11). */
    private val waits = OpenWaits()
    private var closed = false
    private var openPending = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var preview: Surface? = null

    /** Camera thread only: frame numbers to timestamps, for failures and results without SENSOR_TIMESTAMP. */
    private val stamps = CaptureTimestamps(STARTED_KEPT)

    private val updater = RepeatingUpdater<MeteringRectangle>(
        plan = currentPlan,
        post = { task -> handler.post { guarded("repeating request") { task() } } },
        submit = ::submit,
    )

    /** Test hook: the names of the keys this session set on every request it built, in build order. */
    internal val requestKeys = CopyOnWriteArrayList<Set<String>>()

    private val callback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(s: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
            stamps.started(frameNumber, timestamp)?.let { ts -> guarded("late failure") { listener.onFailed(ts) } }
        }

        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
            if (ts != null) {
                guarded("result") { listener.onResult(result, ts, (request.tag as? LongTag)?.id) }
            } else {
                stamps.resultWithoutTimestamp(result.frameNumber)?.let { guarded("result without timestamp") { listener.onFailed(it) } }
            }
        }

        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            stamps.failed(failure.frameNumber)?.let { ts -> guarded("failure") { listener.onFailed(ts) } }
        }

        override fun onCaptureBufferLost(s: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
            if (target == reader?.surface) stamps.failed(frameNumber)?.let { ts -> guarded("lost buffer") { listener.onFailed(ts) } }
        }
    }

    /** Opens the camera, configures preview + RAW and starts the repeating request (current plan). Throws CameraFailure. */
    suspend fun open(previewSurface: Surface) {
        try {
            val camera = openDevice()
            configure(camera, previewSurface)
            // T11: a close or onFatal can quit the looper after configure; a failed post throws instead of waiting.
            waits.runPosted({ handler.post(it) }, START_TIMEOUT_MS, "repeating request did not start within $START_TIMEOUT_MS ms") {
                submit(currentPlan(), null, false)
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private suspend fun openDevice(): CameraDevice {
        val opened = CompletableDeferred<CameraDevice>()
        synchronized(lock) {
            check(!closed) { "session is closed" }
            openPending = true
        }
        val stateCallback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                val keep = synchronized(lock) {
                    openPending = false
                    if (!closed) device = camera
                    !closed
                }
                if (keep) {
                    opened.complete(camera)
                } else {
                    camera.close()
                    thread.quitSafely()
                }
            }

            override fun onDisconnected(camera: CameraDevice) = fail(camera, CameraFailure(null, "camera disconnected"))

            override fun onError(camera: CameraDevice, error: Int) = fail(camera, CameraFailure(error, "camera device error $error"))

            private fun fail(camera: CameraDevice, failure: CameraFailure) {
                val (wasOpen, quit) = synchronized(lock) {
                    val wasPending = openPending
                    openPending = false
                    val wasOpen = device === camera
                    if (wasOpen) device = null
                    wasOpen to (closed && wasPending)
                }
                camera.close()
                opened.completeExceptionally(failure)
                if (wasOpen) guarded("fatal") { listener.onFatal(failure) }
                if (quit) thread.quitSafely()
            }
        }
        try {
            manager.openCamera(cameraId, executor, stateCallback)
        } catch (e: Throwable) {
            synchronized(lock) { openPending = false }
            throw when (e) {
                is CameraAccessException -> CameraFailure(e.reason, e.message ?: "camera access failed")
                is IllegalArgumentException -> CameraFailure(null, "camera refused to open: ${e.message}")
                else -> e
            }
        }
        return waits.await(opened, OPEN_TIMEOUT_MS, "camera did not open within $OPEN_TIMEOUT_MS ms")
    }

    private suspend fun configure(camera: CameraDevice, previewSurface: Surface) {
        val rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, READER_MAX_IMAGES)
        synchronized(lock) {
            if (closed) {
                rawReader.close()
                throw CameraFailure(null, "camera closed")
            }
            reader = rawReader
            preview = previewSurface
        }
        rawReader.setOnImageAvailableListener({ r ->
            var image: Image? = null
            try {
                image = r.acquireNextImage()
                image?.let { listener.onImage(it) }
            } catch (e: Exception) {
                Log.e(TAG, "ZSL image handling failed: ${e.javaClass.simpleName}: ${e.message}", e)
            } finally {
                runCatching { image?.close() }
            }
        }, handler)

        val configured = CompletableDeferred<CameraCaptureSession>()
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(previewSurface), OutputConfiguration(rawReader.surface)),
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
                    configured.completeExceptionally(CameraFailure(null, "session with preview and RAW could not be configured"))
                }
            },
        )
        camera2 {
            config.sessionParameters = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).build()
            camera.createCaptureSession(config)
        }
        waits.await(configured, CONFIGURE_TIMEOUT_MS, "session was not configured within $CONFIGURE_TIMEOUT_MS ms")
    }

    /** Replaces the repeating request with one built from the current plan, on the camera thread. */
    @Volatile private var paused = false

    fun captureNight(plan: com.edgecam.core.night.NightPlan, focus: Float?, id: Long) {
        val (camera, s, targets) = synchronized(lock) {
            if (closed) throw CameraFailure(null, "Camera closed")
            Triple(requireNotNull(device), requireNotNull(session), listOf(requireNotNull(preview), requireNotNull(reader).surface))
        }
        val still = currentPlan().copy(base = plan.frame, frameDurationNs = plan.frameDurationNs)
        val controls = ZslRequests.repeating(still, boostSupported)
        camera2 {
            // Preview requests already in flight can still move the lens after AF is disabled.
            // Night settles at preview cadence. Continuous modes discard the first frames in shootNight.
            val continuous = plan.style != com.edgecam.core.night.BurstStyle.NIGHT
            val requests = buildList {
                fun request(still: Boolean) = build(camera, targets,
                    if (still) controls else ZslRequests.repeating(currentPlan(), boostSupported),
                    null, LongTag(if (still) id else -id)) { rec ->
                    if (focus != null) {
                        rec.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                        rec.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
                    }
                    if (characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true)
                        rec.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                }
                if (!continuous && focus != null) repeat(3) { add(request(false)) }
                repeat(if (continuous) 1 else plan.frames) { add(request(true)) }
            }
            synchronized(lock) {
                paused = true
                if (continuous) {
                    // Some devices drop finite requests during exposure changes. Keep sending
                    // the same tagged request until shootNight restores the preview in finally.
                    s.setRepeatingRequest(requests.single(), callback, handler)
                    return@synchronized
                }
                s.stopRepeating()
                s.captureBurst(requests, callback, handler)
                // Camera2 drains the finite burst before the next repeating request. Keep the
                // stream running so the HAL can return the final still without waiting for timeout.
                paused = false
                refreshRepeating()
            }
        }
    }

    fun resumePreview() {
        paused = false
        refreshRepeating()
    }

    fun refreshRepeating() = updater.refresh()

    /**
     * Camera thread (posted by [RepeatingUpdater]): sends the repeating request for [plan] or, with [trigger], one
     * preview-only AF trigger. A closed session ignores it. Throws CameraFailure.
     */
    private fun submit(plan: HdrPlan, region: MeteringRectangle?, trigger: Boolean) {
        val (camera, s, targets) = synchronized(lock) {
            if (closed) return
            val targets = if (trigger) listOfNotNull(preview) else listOfNotNull(preview, reader?.surface)
            Triple(device ?: return, session ?: return, targets)
        }
        if (targets.isEmpty() || paused) return
        camera2 {
            if (trigger) {
                val request = build(camera, targets, ZslRequests.repeating(plan, boostSupported), region, null) {
                    it.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                }
                s.capture(request, callback, handler)
            } else {
                val request = build(camera, targets, ZslRequests.repeating(plan, boostSupported), region, null)
                synchronized(lock) { if (!paused && !closed) s.setRepeatingRequest(request, callback, handler) }
            }
        }
    }

    /** Submits the long-frame request of [plan] tagged [id]. False if the plan has no long frame or the session is closed. */
    fun captureLong(plan: HdrPlan, id: Long): Boolean {
        val controls = ZslRequests.long(plan, boostSupported) ?: return false
        val (camera, s, raw) = synchronized(lock) {
            if (closed) return false
            Triple(device ?: return false, session ?: return false, reader?.surface ?: return false)
        }
        camera2 { s.capture(build(camera, listOf(raw), controls, null, LongTag(id)), callback, handler) }
        return true
    }

    /**
     * Focuses on the point ([AfRegion.rect] in the active array): on the camera thread, the repeating request gets the
     * AF region and one preview-only request triggers AF, both built from the plan current then. No-op if the camera
     * has no AF regions.
     */
    fun focusAt(xNorm: Float, yNorm: Float) {
        val active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        if ((characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) < 1) return
        val r = AfRegion.rect(xNorm, yNorm, active.width(), active.height())
        updater.focus(MeteringRectangle(r[0], r[1], r[2], r[3], MeteringRectangle.METERING_WEIGHT_MAX))
    }

    private fun build(
        camera: CameraDevice,
        targets: List<Surface>,
        controls: Map<ZslControl, Number>,
        region: MeteringRectangle?,
        tag: Any?,
        extra: (Recorder) -> Unit = {},
    ): CaptureRequest {
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        targets.forEach(builder::addTarget)
        val rec = Recorder(builder)
        for ((control, value) in controls) apply(rec, control, value)
        region?.let { rec.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)) }
        extra(rec)
        tag?.let(builder::setTag)
        requestKeys += rec.keys.toSet()
        return builder.build()
    }

    /** Sets keys on a builder and remembers their names (the [requestKeys] test hook). */
    class Recorder(private val builder: CaptureRequest.Builder) {
        val keys = LinkedHashSet<String>()

        fun <T> set(key: CaptureRequest.Key<T>, value: T) {
            builder.set(key, value)
            keys += key.name
        }
    }

    private fun apply(rec: Recorder, control: ZslControl, value: Number) {
        when (control) {
            ZslControl.CONTROL_MODE -> rec.set(CaptureRequest.CONTROL_MODE, value.toInt())
            ZslControl.CONTROL_AE_MODE -> rec.set(CaptureRequest.CONTROL_AE_MODE, value.toInt())
            ZslControl.SENSOR_EXPOSURE_TIME -> rec.set(CaptureRequest.SENSOR_EXPOSURE_TIME, value.toLong())
            ZslControl.SENSOR_SENSITIVITY -> rec.set(CaptureRequest.SENSOR_SENSITIVITY, value.toInt())
            ZslControl.SENSOR_FRAME_DURATION -> rec.set(CaptureRequest.SENSOR_FRAME_DURATION, value.toLong())
            ZslControl.CONTROL_AWB_MODE -> rec.set(CaptureRequest.CONTROL_AWB_MODE, value.toInt())
            ZslControl.CONTROL_AF_MODE -> rec.set(CaptureRequest.CONTROL_AF_MODE, value.toInt())
            ZslControl.NOISE_REDUCTION_MODE -> rec.set(CaptureRequest.NOISE_REDUCTION_MODE, value.toInt())
            ZslControl.EDGE_MODE -> rec.set(CaptureRequest.EDGE_MODE, value.toInt())
            ZslControl.HOT_PIXEL_MODE -> rec.set(CaptureRequest.HOT_PIXEL_MODE, value.toInt())
            ZslControl.STATISTICS_LENS_SHADING_MAP_MODE -> rec.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, value.toInt())
            ZslControl.CONTROL_POST_RAW_SENSITIVITY_BOOST -> rec.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, value.toInt())
        }
    }

    /** Releases the session, device and reader on the camera thread (never under an image copy), then the thread. */
    override fun close() {
        val quit: Boolean
        val s: CameraCaptureSession?
        val d: CameraDevice?
        val r: ImageReader?
        synchronized(lock) {
            if (closed) return
            closed = true
            quit = !openPending
            s = session
            d = device
            r = reader
            session = null
            device = null
            reader = null
        }
        waits.closeAll()
        runOnCameraThread {
            runCatching { s?.close() }
            runCatching { d?.close() }
            runCatching { r?.close() }
        }
        if (quit) thread.quitSafely()
    }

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

    /** Camera2 calls: CameraAccessException becomes CameraFailure; a session closed under us is "camera closed". */
    private inline fun <T> camera2(block: () -> T): T = try {
        block()
    } catch (e: CameraAccessException) {
        throw CameraFailure(e.reason, e.message ?: "camera access failed")
    } catch (e: IllegalStateException) {
        if (synchronized(lock) { closed }) throw CameraFailure(null, "camera closed") else throw e
    }

    /** Listener errors on the camera thread would kill the process; they are logged instead. */
    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.e(TAG, "ZSL $what handling failed: ${t.javaClass.simpleName}: ${t.message}", t)
        }
    }

    companion object {
        private const val TAG = "EdgeCam"
        private const val OPEN_TIMEOUT_MS = 10_000L
        private const val CONFIGURE_TIMEOUT_MS = 10_000L
        private const val START_TIMEOUT_MS = 5_000L
        private const val CLOSE_WAIT_MS = 5_000L
        private const val READER_MAX_IMAGES = 4
        private const val STARTED_KEPT = 64

        /** Spec 6.2: the largest 4:3 PRIVATE size up to 1920x1440 ([PreviewSize.choose]); the caller sets it on its surface. */
        fun previewSize(c: CameraCharacteristics): Size {
            val sizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.PRIVATE).orEmpty()
            val (w, h) = ZslHdrCamera.previewSizeOf(sizes.map { it.width to it.height })
            return Size(w, h)
        }

    }
}

package com.edgecam.camera.hdr

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import com.edgecam.camera.BurstCapturer
import com.edgecam.camera.CameraFailure
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.FrameEntries
import com.edgecam.core.BurstManifest
import com.edgecam.core.FrameEntry
import com.edgecam.core.RequestedSettings
import com.edgecam.core.hdr.FramePool
import com.edgecam.core.hdr.HdrMetering
import com.edgecam.core.hdr.HdrPlan
import com.edgecam.core.hdr.HdrSettings
import com.edgecam.core.hdr.HdrTuning
import com.edgecam.core.hdr.Orientation
import com.edgecam.core.hdr.PreviewSize
import com.edgecam.core.hdr.RawMeter
import com.edgecam.core.hdr.RingEntry
import com.edgecam.core.hdr.ZslRing
import com.edgecam.core.DeviceProfile
import com.edgecam.core.hdr.DetachedFrame
import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.night.BurstStyle
import com.edgecam.core.night.NightPlan
import com.edgecam.core.night.NightSettings
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The HDR camera (spec 6.2): a [ZslSession] feeding a [ZslRing] of `settings.baseFrames` through a [ZslEngine]; the
 * [pool] is the caller's (`2 * baseFrames + 1` buffers of the RAW size) and outlives the camera. Every RAW image is
 * copied (rows compacted) into a ring buffer on the camera thread; every [HdrTuning.meterEveryNthFrame]-th ring frame
 * is metered ([PlanTracker]) and a new plan replaces the repeating request.
 */
class ZslHdrCamera(
    context: Context,
    private val pool: FramePool,
    private val tuning: HdrTuning = HdrTuning(),
    private val nightSettings: NightSettings? = null,
    private val profile: DeviceProfile? = null,
    private val style: BurstStyle = BurstStyle.NIGHT,
) : HdrCamera {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(CameraManager::class.java)

    private val _state = MutableStateFlow<HdrCameraState>(HdrCameraState.Closed)
    override val state: StateFlow<HdrCameraState> = _state.asStateFlow()
    private val _shutterReady = MutableStateFlow(false)
    override val shutterReady: StateFlow<Boolean> = _shutterReady.asStateFlow()

    private val lock = Any()
    private var active: Active? = null
    private val shotMutex = Mutex()
    private val longIds = AtomicLong()

    private class Result(val result: TotalCaptureResult, val longId: Long?)

    private inner class Active(
        val cameraId: String,
        val characteristics: CameraCharacteristics,
        val rawSize: Size,
        val settings: HdrSettings,
        val boostSupported: Boolean,
        val tracker: PlanTracker,
    ) : ZslSession.Listener {
        val night = nightSettings?.let { NightController(appContext, cameraId, characteristics, rawSize, it, profile, style) }
        val engine = ZslEngine<Result, RingPayload>(
            ring = ZslRing(if (night == null) settings.baseFrames else 1, pool),
            describe = ::describe,
            clockNs = SystemClock::elapsedRealtimeNanos,
            frameDurationNs = { plan().frameDurationNs },
            onTagged = { id, frame ->
                val burst = night?.burst
                burst != null && burst.id == id && frame.entry.complete && burst.frames.trySend(frame).isSuccess
            },
            onChange = ::publish,
        )
        val session = ZslSession(appContext, cameraId, characteristics, rawSize, boostSupported, ::plan, this)
        private var lastPublished: HdrCameraState.Previewing? = null

        fun plan(): HdrPlan {
            val base = synchronized(tracker) { tracker.plan }
            val vf = night?.viewfinder ?: return base
            return base.copy(base = vf.viewfinder, frameDurationNs = vf.viewfinderFrameDurationNs, previewBoost = vf.previewBoost)
        }

        override fun onImage(image: Image) {
            engine.onImage(image.timestamp) { buffer ->
                check(image.width == rawSize.width && image.height == rawSize.height) {
                    "image is ${image.width}x${image.height}, stream is ${rawSize.width}x${rawSize.height}"
                }
                val plane = image.planes[0]
                check(plane.pixelStride == 2) { "RAW_SENSOR pixel stride ${plane.pixelStride}, expected 2" }
                RowCompactor.copy(plane.buffer, plane.rowStride, rawSize.width * 2, rawSize.height, buffer)
            }
        }

        override fun onResult(result: TotalCaptureResult, timestampNs: Long, longId: Long?) {
            engine.onResult(timestampNs, Result(result, longId))
        }

        override fun onFailed(timestampNs: Long) = engine.onFailed(timestampNs)

        override fun onFatal(failure: CameraFailure) {
            Log.e(TAG, "HDR camera failed: ${failure.message}")
            teardown(this, HdrCameraState.Failed(failure.message ?: "camera failed"))
        }

        /** Camera thread, before the commit: the manifest entry, the ring entry, and metering of ring frames. */
        private fun describe(ts: Long, r: Result, buffer: ByteBuffer): ZslEngine.Described<RingPayload> {
            val role = if (r.longId != null && night == null) ROLE_LONG else ROLE_BASE
            val full = FrameEntries.fromResult(characteristics, r.result, ts, null, true, false, null, emptyMap(), role)
            val exposure = full.exposureTimeNs
            val iso = full.iso
            val complete = exposure != null && iso != null
            val entry = full.copy(complete = complete) // the manifest says what the ring entry says
            if (r.longId == null && exposure != null && iso != null) meter(entry, exposure, iso, buffer, r.result)
            val ringEntry = RingEntry(ts, exposure ?: 0L, iso ?: 0, complete)
            return ZslEngine.Described(ringEntry, RingPayload(entry, r.result), r.longId)
        }

        private fun meter(entry: FrameEntry, exposure: Long, iso: Int, buffer: ByteBuffer, result: TotalCaptureResult) {
            val black = (entry.dynamicBlackLevel ?: entry.blackLevel?.map { it.toFloat() })?.takeIf { it.size == 4 } ?: return
            val white = entry.dynamicWhiteLevel ?: entry.whiteLevel ?: return
            if (night != null) {
                if (night.update(result, entry.sensorTimestampNs, ExposurePart(exposure, iso), black.toFloatArray(), white, buffer))
                    session.refreshRepeating()
                return
            }
            val next = synchronized(tracker) {
                tracker.onBaseFrame(exposure, iso, SystemClock.elapsedRealtimeNanos()) {
                    RawMeter.stats(buffer, rawSize.width, rawSize.height, black.toFloatArray(), white)
                }
            } ?: return
            session.refreshRepeating()
            publish()
        }

        /** Shutter readiness and the Previewing state (only when something a viewer shows has changed). */
        fun publish() {
            if (synchronized(lock) { active !== this }) return // a closed camera's late release changes nothing
            if (night != null) {
                val planned = night.plan ?: return
                synchronized(lock) {
                    if (active !== this || night.burst != null) return
                    _shutterReady.value = pool.free >= planned.frames
                    _state.value = HdrCameraState.NightPreview(planned)
                }
                return
            }
            val ready = engine.canShoot(settings.baseFrames + 1)
            val next = HdrCameraState.Previewing(plan(), ready, engine.ringFps())
            synchronized(this) {
                if (synchronized(lock) { active !== this }) return
                _shutterReady.value = ready
                val last = lastPublished
                if (last != null && last.plan == next.plan && last.canShoot == next.canShoot &&
                    abs(last.ringFps - next.ringFps) < FPS_STEP
                ) return
                lastPublished = next
                _state.value = next
            }
        }
    }

    override suspend fun open(cameraId: String, preview: Surface, settings: HdrSettings) {
        close()
        val a = try {
            val c = manager.getCameraCharacteristics(cameraId)
            val rawSize = rawSize(c) ?: throw CameraFailure(null, NO_RAW_STREAM)
            require(pool.bufferBytes == rawSize.width * rawSize.height * 2) {
                "pool buffers hold ${pool.bufferBytes} bytes, the ${rawSize.width}x${rawSize.height} RAW stream needs " +
                    "${rawSize.width * rawSize.height * 2}"
            }
            val limits = SensorLimitsReader.read(c, rawSize)
            val tracker = PlanTracker(HdrMetering(limits, tuning), PlanTracker.initialPlan(limits, tuning), settings.bracket, tuning)
            Active(cameraId, c, rawSize, settings, limits.boostSupported, tracker)
        } catch (e: Exception) {
            _state.value = HdrCameraState.Failed(e.message ?: e.javaClass.simpleName)
            throw e
        }
        synchronized(lock) { active = a }
        try {
            a.night?.gyro?.start()
            a.session.open(preview)
        } catch (t: Throwable) {
            teardown(a, HdrCameraState.Failed(t.message ?: t.javaClass.simpleName))
            throw t
        }
        a.publish()
    }

    override suspend fun shoot(deviceOrientation: Int): Shot = shotMutex.withLock {
        val a = synchronized(lock) { active } ?: throw CameraFailure(null, "camera is not open")
        val shutterNs = SystemClock.elapsedRealtimeNanos()
        a.night?.let { return@withLock shootNight(a, it, shutterNs, deviceOrientation) }
        val plan = a.plan()
        val warnings = ArrayList<String>()
        var longId: Long? = null
        // Final review I1: no long frame when its ratio to the ring's exposure (what the base frames will be) is too low.
        when (val start = LongFrameGate.atPress(plan.long, a.settings.bracket, a.engine.target(shutterNs), tuning.keepLongRatio)) {
            is LongFrameGate.Start.Skip -> warnings += start.warning
            LongFrameGate.Start.Request -> {
                val id = longIds.incrementAndGet()
                try {
                    if (a.session.captureLong(plan, id)) longId = id
                } catch (e: CameraFailure) {
                    Log.w(TAG, "long frame request failed: ${e.message}")
                    warnings += ZslEngine.LONG_MISSING
                }
            }
            LongFrameGate.Start.None -> {}
        }
        val collected = a.engine.collect(shutterNs, a.settings.baseFrames, longId)
        val framesReadyNs = SystemClock.elapsedRealtimeNanos()
        try {
            // The selection can move between the check above and collect: check the frames actually collected.
            val long = collected.long
            val drop = LongFrameGate.afterCollect(long?.entry, collected.base.lastOrNull()?.entry, tuning.keepLongRatio)
            drop?.let { warnings += it }
            val longKept = long != null && drop == null
            if (!longKept) long?.release()
            // I2: ascending by sensor timestamp, the long frame where it falls (the manifest follows this order).
            val frames = collected.ordered(keepLong = longKept)
            val c = a.characteristics
            val baseEntry = collected.base.last().payload.entry
            val tags = buildMap {
                put("mode", "hdr-zsl")
                plan.long?.takeIf { longKept }?.let {
                    put("longExposureNs", it.exposureNs.toString())
                    put("longIso", it.iso.toString())
                }
            }
            val manifest = BurstManifest(
                appVersion = appVersion(),
                model = Build.MODEL,
                buildFingerprint = Build.FINGERPRINT,
                cameraId = a.cameraId,
                captureFormat = "RAW16",
                width = a.rawSize.width,
                height = a.rawSize.height,
                cfa = BurstCapturer.cfaName(c),
                requested = RequestedSettings(
                    frameCount = frames.size,
                    manual = true,
                    exposureTimeNs = baseEntry.exposureTimeNs,
                    iso = baseEntry.iso,
                    frameDurationNs = baseEntry.frameDurationNs ?: plan.frameDurationNs,
                    extraTags = tags,
                ),
                frames = frames.map { it.payload.entry },
                gyro = emptyList(),
                temperatures = emptyList(),
            )
            val rotation = Orientation.jpegRotation(
                c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
                Orientation.roundToQuadrant(deviceOrientation),
                backFacing = c.get(CameraCharacteristics.LENS_FACING) != CameraMetadata.LENS_FACING_FRONT,
            )
            Shot(
                cameraId = a.cameraId,
                shutterNs = shutterNs,
                longFrameNs = collected.longArrivedNs,
                framesReadyNs = framesReadyNs,
                frames = frames,
                manifest = manifest,
                color = DngColorReader.read(c, a.rawSize.width, a.rawSize.height),
                plan = plan,
                ringFps = a.engine.ringFps(),
                rotationDegrees = rotation,
                warnings = warnings + collected.warnings,
                characteristics = c,
                onReleased = a::publish,
            )
        } catch (t: Throwable) {
            collected.release()
            a.publish()
            throw t
        }
    }

    private suspend fun shootNight(a: Active, night: NightController, shutter: Long, orientation: Int): Shot {
        val metered = night.plan ?: throw CameraFailure(null, "Night metering is starting")
        val plan = NightCaptureLogic.limited(metered, pool.free)
        val burst = NightBurst(longIds.incrementAndGet(), plan.frames)
        val frames = mutableListOf<DetachedFrame<RingPayload>>()
        val warnings = mutableListOf<String>()
        night.warning?.let(warnings::add)
        if (plan.frames < metered.frames) warnings += "reduced to ${plan.frames} frames: buffers in use"
        val fps = a.engine.ringFps()
        synchronized(lock) {
            if (active !== a) throw CameraFailure(null, "Camera closed")
            night.burst = burst
            _shutterReady.value = false
        }
        var handedOff = false
        try {
            val focus = if (style == BurstStyle.ASTRO && night.focus != null) 0f else night.focus
            var settling = if (style != BurstStyle.NIGHT && focus != null) 3 else 0
            a.session.captureNight(plan, focus, burst.id)
            // Allow the device to drain preview requests and switch sensor cadence.
            val startupNs = if (style == BurstStyle.NIGHT) 2_000_000_000L else 6_000_000_000L
            val deadline = shutter + plan.captureNs + settling * plan.frameDurationNs + startupNs
            while (frames.size < plan.frames) {
                val now = SystemClock.elapsedRealtimeNanos()
                if (now >= deadline) break
                synchronized(lock) {
                    if (active !== a) throw CameraFailure(null, "Camera closed")
                    _state.value = HdrCameraState.Capturing(frames.size, plan.frames, NightCaptureLogic.remaining(plan, now - shutter, frames.size))
                }
                withTimeoutOrNull(100) {
                    val frame = burst.frames.receive()
                    if (settling > 0) {
                        settling--
                        frame.release()
                    } else frames.add(frame)
                }
            }
            NightCaptureLogic.warning(plan, frames.size)?.let(warnings::add)
            frames.sortBy { it.entry.timestampNs }
            val ready = SystemClock.elapsedRealtimeNanos()
            val c = a.characteristics
            val last = frames.last().entry
            val manifest = BurstManifest(
                appVersion = appVersion(), model = Build.MODEL, buildFingerprint = Build.FINGERPRINT,
                cameraId = a.cameraId, captureFormat = "RAW16", width = a.rawSize.width, height = a.rawSize.height,
                cfa = BurstCapturer.cfaName(c),
                requested = RequestedSettings(frameCount = plan.frames, manual = true, exposureTimeNs = plan.frame.exposureNs,
                    iso = plan.frame.iso, frameDurationNs = plan.frameDurationNs, extraTags = NightCaptureLogic.tags(plan)),
                frames = frames.map { it.payload.entry },
                gyro = night.gyro.samples(frames.first().entry.timestampNs - 100_000_000L,
                    last.timestampNs + last.exposureNs + 100_000_000L),
                temperatures = emptyList(),
            )
            val rotation = Orientation.jpegRotation(c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
                Orientation.roundToQuadrant(orientation), c.get(CameraCharacteristics.LENS_FACING) != CameraMetadata.LENS_FACING_FRONT)
            return Shot(a.cameraId, shutter, null, ready, frames, manifest,
                DngColorReader.read(c, a.rawSize.width, a.rawSize.height), plan, fps, rotation, warnings, c, a::publish)
                .also { handedOff = true }
        } finally {
            night.burst = null
            burst.frames.cancel()
            if (!handedOff) frames.forEach { it.release() }
            if (synchronized(lock) { active === a }) {
                a.session.resumePreview()
                a.publish()
            }
        }
    }

    internal fun forceNightPlan(plan: NightPlan) {
        val night = synchronized(lock) { active }?.night ?: return
        night.forced = true
        night.plan = plan
    }

    override suspend fun focusAt(xNorm: Float, yNorm: Float) {
        synchronized(lock) { active }?.session?.focusAt(xNorm, yNorm)
    }

    /** Blocks up to a few seconds while the camera thread releases the session; prefer [closeAsync] on the main thread. */
    override fun close() {
        val a = synchronized(lock) { active } ?: return
        teardown(a, HdrCameraState.Closed)
    }

    /** Stops [a] (if still active): the engine first (ring buffers back to the pool), then the Camera2 session. */
    private fun teardown(a: Active, end: HdrCameraState) {
        val wasActive = synchronized(lock) {
            if (active !== a) false else {
                active = null
                true
            }
        }
        a.night?.burst?.frames?.close(CameraFailure(null, "Camera closed"))
        a.night?.gyro?.stop()
        a.engine.close()
        a.session.close()
        // Under a's monitor, so a publish that saw `a` still active cannot overwrite the end state afterwards.
        if (wasActive) synchronized(a) {
            _shutterReady.value = false
            _state.value = end
        }
    }

    /** Test hook: sets the plan, stops metering and replaces the repeating request. */
    internal fun forcePlan(plan: HdrPlan) {
        val a = synchronized(lock) { active } ?: return
        synchronized(a.tracker) { a.tracker.force(plan) }
        a.session.refreshRepeating()
        a.publish()
    }

    /** Test hook: frames in the ring now. */
    internal fun ringSize(): Int = synchronized(lock) { active }?.engine?.ringSize() ?: 0

    /** Test hook: the keys set on every request the session built. */
    internal fun requestKeys(): List<Set<String>> = synchronized(lock) { active }?.session?.requestKeys?.toList().orEmpty()

    private fun appVersion(): String = try {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName ?: "unknown"
    } catch (e: Exception) {
        "unknown"
    }

    companion object {
        const val ROLE_BASE = "base"
        const val ROLE_LONG = "long"
        const val NO_RAW_STREAM = "This camera has no RAW stream"

        /**
         * The RAW stream size [open] uses (the largest RAW_SENSOR size, [BurstCapturer.streamSize]), or null when the
         * camera lacks the RAW capability or advertises no RAW size (spec 11). Size the [FramePool] from it.
         */
        fun rawSize(c: CameraCharacteristics): Size? =
            rawSizeOf(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)) {
                BurstCapturer.streamSize(c, CaptureSettings("", 1, ImageFormat.RAW_SENSOR))
            }

        /** The preview size the session expects on the caller's surface ([ZslSession.previewSize]). */
        fun previewSize(c: CameraCharacteristics): Size = ZslSession.previewSize(c)

        /** The decision of [rawSize]: RAW capability required, then whatever [streamSize] picks; no sizes gives null. */
        internal fun <T> rawSizeOf(capabilities: IntArray?, streamSize: () -> T): T? {
            if (capabilities == null || CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW !in capabilities) return null
            return try {
                streamSize()
            } catch (e: IllegalArgumentException) {
                null
            }
        }

        /** The decision of [previewSize] on (width, height) pairs. */
        internal fun previewSizeOf(privateSizes: List<Pair<Int, Int>>): Pair<Int, Int> {
            require(privateSizes.isNotEmpty()) { "camera has no PRIVATE output sizes" }
            return PreviewSize.choose(privateSizes)
        }
        private const val TAG = "EdgeCam"
        private const val FPS_STEP = 0.5
    }
}

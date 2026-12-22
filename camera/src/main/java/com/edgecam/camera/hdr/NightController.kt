package com.edgecam.camera.hdr

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.SystemClock
import android.util.Size
import com.edgecam.camera.CameraFailure
import com.edgecam.camera.GyroRecorder
import com.edgecam.core.DeviceProfile
import com.edgecam.core.hdr.DetachedFrame
import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.RawMeter
import com.edgecam.core.night.*
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.hypot
import kotlinx.coroutines.channels.Channel

internal object NightCaptureLogic {
    /** Sensor startup varies, so this counts the exposures still needed after each delivered frame. */
    fun remaining(plan: NightPlan, received: Int): Long = (plan.frames - received).coerceAtLeast(0) * plan.frameDurationNs

    fun limited(plan: NightPlan, free: Int): NightPlan {
        if (free < 3) throw CameraFailure(null, "Processing previous photo")
        val frames = minOf(plan.frames, free)
        return plan.copy(frames = frames, captureNs = frames * plan.frameDurationNs)
    }

    fun warning(plan: NightPlan, received: Int): String? {
        if (received < 3) throw CameraFailure(null, "Only $received of ${plan.frames} burst frames arrived")
        return if (received < plan.frames) "$received of ${plan.frames} frames arrived" else null
    }

    fun tags(plan: NightPlan) = mapOf(
        "mode" to plan.style.jobMode, "tripod" to plan.tripod.toString(), "motionSource" to plan.motion.source.name,
        "speedPxPerS" to String.format(Locale.ROOT, "%.1f", plan.motion.speedPxPerS),
    )
}

/**
 * Runs one measurement at a time on [executor], so slow motion metering cannot hold up the camera thread, which also
 * delivers frames and applies exposure changes. [offer] and [take] belong to one caller thread.
 */
internal class LatestResult<T>(private val executor: Executor) {
    private class Done<T>(val value: T?)
    private val done = AtomicReference<Done<T>?>()
    private var busy = false

    /** Starts [measure] unless one is running or its result has not been taken. */
    fun offer(measure: () -> T?) {
        if (busy) return
        busy = true
        executor.execute { done.set(Done(runCatching(measure).getOrNull())) }
    }

    /** Calls [use] once with each finished measurement. False when there is none. */
    fun take(use: (T?) -> Unit): Boolean {
        val d = done.getAndSet(null) ?: return false
        busy = false
        use(d.value)
        return true
    }
}

/** A unique request ID keeps delayed frames from an earlier burst out of the next one. */
internal class NightBurst(val id: Long, count: Int) {
    val frames = Channel<DetachedFrame<RingPayload>>(count, onUndeliveredElement = { it.release() })
}

internal class NightController(
    context: Context, id: String, c: CameraCharacteristics, private val size: Size,
    private val settings: NightSettings, profile: DeviceProfile?, private val style: BurstStyle,
    lightingHz: Int,
) {
    val gyro = GyroRecorder(context)
    private val tuning = NightParams.tuning(settings)
    private val limits = SensorLimitsReader.read(c, size)
    private val planner = NightPlanner(limits, tuning, lightingHz)
    private val residual = OisResidual.fromProfile(profile, id)
    val warning = residual.second.takeUnless { it == "profile" }
    private val estimator = MotionEstimator(MotionTuning(), residual.first)
    private val meter = MotionMeter() // used on the worker only
    private val worker = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(),
        { Thread(it, "EdgeCamMotion") }, ThreadPoolExecutor.DiscardPolicy())
    private val flows = LatestResult<FlowEstimate>(worker)
    private val sensorWidth = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width
    private val arrayWidth = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.width ?: size.width
    private val radius = hypot(size.width.toDouble(), size.height.toDouble()) / 2
    private var previous: Thumbnail? = null
    private var count = 0
    private var lastChange = 0L
    @Volatile var plan: NightPlan? = null
    @Volatile var viewfinder: NightPlan? = null
    @Volatile var focus: Float? = null
    @Volatile var burst: NightBurst? = null
    @Volatile var forced = false

    fun stop() {
        gyro.stop()
        worker.shutdown()
    }

    // Camera thread only. Return true when the preview request needs replacing.
    fun update(result: TotalCaptureResult, ts: Long, actual: ExposurePart, black: FloatArray, white: Int, buffer: ByteBuffer): Boolean {
        if (burst != null || forced) return false
        focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
        if (++count % tuning.meterEveryNthFrame != 0) return false
        val stats = RawMeter.stats(buffer, size.width, size.height, black, white)
        val thumb = MotionThumbnail.fromRaw16(buffer, size.width, size.height, black, ts)
        val before = previous
        previous = thumb
        val focal = result.get(CaptureResult.LENS_FOCAL_LENGTH)
        val speed = if (focal != null && sensorWidth != null && sensorWidth > 0) {
            val start = ts - 1_000_000_000
            GyroMotion.speedPxPerS(gyro.samples(start, ts), start, ts, GyroMotion.focalPx(focal, sensorWidth, arrayWidth), radius)
        } else null
        // The flow is from an earlier metered frame. Until the first one is ready the estimator uses the gyro alone.
        val fresh = flows.take { estimator.update(it, ts, speed) }
        if (!fresh && estimator.current().source == MotionSource.NONE) estimator.update(null, ts, speed)
        if (before != null) flows.offer { meter.flow(before, thumb) }
        val next = planner.plan(stats, actual, estimator.current())
        if (forced || burst != null) return false
        plan = style.adapt(next, limits, settings)
        val current = viewfinder
        val now = SystemClock.elapsedRealtimeNanos()
        if (current != null && !planner.viewfinderChanged(next, current, now, lastChange)) return false
        viewfinder = next
        lastChange = now
        return true
    }
}

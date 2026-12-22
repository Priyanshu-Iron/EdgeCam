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
import kotlin.math.hypot
import kotlinx.coroutines.channels.Channel

internal object NightCaptureLogic {
    fun remaining(plan: NightPlan, elapsed: Long, received: Int = 0): Long {
        if (plan.style == BurstStyle.NIGHT) return (plan.captureNs - elapsed).coerceAtLeast(0L)
        // Sensor startup varies. Count the exposures still needed after each delivered frame.
        return (plan.frames - received).coerceAtLeast(0) * plan.frameDurationNs
    }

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

/** A unique request ID keeps delayed frames from an earlier burst out of the next one. */
internal class NightBurst(val id: Long, count: Int) {
    val frames = Channel<DetachedFrame<RingPayload>>(count, onUndeliveredElement = { it.release() })
}

internal class NightController(
    context: Context, id: String, c: CameraCharacteristics, private val size: Size,
    private val settings: NightSettings, profile: DeviceProfile?, private val style: BurstStyle,
) {
    val gyro = GyroRecorder(context)
    private val tuning = NightParams.tuning(settings)
    private val limits = SensorLimitsReader.read(c, size)
    private val planner = NightPlanner(limits, tuning)
    private val residual = OisResidual.fromProfile(profile, id)
    val warning = residual.second.takeUnless { it == "profile" }
    private val estimator = MotionEstimator(MotionTuning(), residual.first)
    private val meter = MotionMeter()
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

    // Camera thread only. Return true when the preview request needs replacing.
    fun update(result: TotalCaptureResult, ts: Long, actual: ExposurePart, black: FloatArray, white: Int, buffer: ByteBuffer): Boolean {
        if (burst != null || forced) return false
        focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
        if (++count % tuning.meterEveryNthFrame != 0) return false
        val stats = RawMeter.stats(buffer, size.width, size.height, black, white)
        val thumb = MotionThumbnail.fromRaw16(buffer, size.width, size.height, black, ts)
        val flow = previous?.let { meter.flow(it, thumb) }
        previous = thumb
        val focal = result.get(CaptureResult.LENS_FOCAL_LENGTH)
        val speed = if (focal != null && sensorWidth != null && sensorWidth > 0) {
            val start = ts - 1_000_000_000
            GyroMotion.speedPxPerS(gyro.samples(start, ts), start, ts, GyroMotion.focalPx(focal, sensorWidth, arrayWidth), radius)
        } else null
        val next = planner.plan(stats, actual, estimator.update(flow, ts, speed))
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

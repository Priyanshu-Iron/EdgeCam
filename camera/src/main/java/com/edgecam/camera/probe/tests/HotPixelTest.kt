package com.edgecam.camera.probe.tests

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.util.Log
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.TestResult
import com.edgecam.core.probe.ProbeFailure
import com.edgecam.core.probe.ProbeTest
import com.edgecam.core.verdicts.HotPixelVerdict
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonObject

/**
 * Whether the HAL corrects hot pixels only when asked (spec 4.6): lens covered, ISO 1600, the longest exposure the
 * long exposure test found; 8 frames with hot pixel mode off and 8 on high quality, both saved. Counts are over the
 * full frame, summed over the four colour planes.
 */
class HotPixelTest(private val env: ProbeEnvironment) : ProbeTest {
    override val name = ProbeTestNames.HAL_HOT_PIXEL
    override val timeoutMs = 600_000L

    /** One 8-frame burst at a hot pixel mode, reduced to its hot pixel count, dark signal and folder; the frames are not kept. */
    private class Burst(val hotPixelCount: Int, val darkSignalDn: Double, val folder: String)

    override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
        awaitSetup(INSTRUCTION)
        val characteristics = env.dumper.characteristics(cameraId)
        val exposureRange = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)) { "no exposure range" }
        val isoRange = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)) { "no ISO range" }
        val saved = env.profiles.load()?.cameras?.get(cameraId)?.tests?.get(ProbeTestNames.LONG_EXPOSURE)
        val plan = hotPixelPlan(saved?.evidence, exposureRange.upper, isoRange.lower, isoRange.upper)
        Log.i(TAG, "halHotPixelCorrection plan: $plan")

        val meter = PatchMeter(env, cameraId)
        val off = capture(cameraId, meter, plan, CameraMetadata.HOT_PIXEL_MODE_OFF)
        val on = capture(cameraId, meter, plan, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY)
        val offCount = off.hotPixelCount
        val onCount = on.hotPixelCount
        val darkSignalDn = (off.darkSignalDn + on.darkSignalDn) / 2
        val (verdict, finding, reason) = HotPixelVerdict.evaluate(offCount, onCount, darkSignalDn)
        val evidence = hotPixelEvidence(offCount, onCount, darkSignalDn, plan.exposureNs, plan.iso, finding, listOf(off.folder, on.folder))
        Log.i(TAG, "halHotPixelCorrection: $verdict $finding $reason ${JsonObject(evidence)}")
        return TestResult(verdict, reason = reason ?: finding.name, evidence = JsonObject(evidence))
    }

    private suspend fun capture(cameraId: String, meter: PatchMeter, plan: HotPixelPlan, hotPixelMode: Int): Burst {
        val characteristics = env.dumper.characteristics(cameraId)
        val recorder = TagRecorder()
        val settings = CaptureSettings(
            cameraId = cameraId,
            frameCount = FRAMES,
            format = rawFormat(env, cameraId),
            manual = true,
            exposureTimeNs = plan.exposureNs,
            iso = plan.iso,
            frameDurationNs = plan.exposureNs,
            hotPixelMode = hotPixelMode,
            withPreview = false,
            persist = true,
        ).let { base ->
            plan.configuration?.let { longExposureSettings(it, recorder, plan.exposureNs, plan.iso)(base) } ?: base
        }
        val frames = arrayOfNulls<ShortArray>(FRAMES)
        val signals = ConcurrentHashMap<Int, Double>()
        var width = 0
        var height = 0
        val burst = env.capturer.capture(settings) { index, frame, result ->
            if (index !in 0 until FRAMES) return@capture
            val samples = ShortArray(frame.width * frame.height)
            frame.samples.duplicate().also { it.clear() }.get(samples)
            frames[index] = samples
            width = frame.width
            height = frame.height
            if (result != null) {
                val black = meter.blackLevels(characteristics, result).average()
                var sum = 0L
                for (v in samples) sum += v.toInt() and 0xFFFF
                signals[index] = sum.toDouble() / samples.size - black
            }
        }
        if (frames.any { it == null } || signals.size < FRAMES) throw ProbeFailure(null, "frame metadata missing")
        val folder = burst.folder ?: throw ProbeFailure(null, "burst not saved")
        Log.i(TAG, "halHotPixelCorrection mode $hotPixelMode: ${folder.name}, extras ${recorder.accepted} accepted ${recorder.rejected} rejected")
        // Counted here so this burst's full frames are garbage before the next burst is captured.
        val count = hotPixelCountOfFrames(frames.map { checkNotNull(it) }, width, height)
        return Burst(count, signals.values.average(), folder.name)
    }

    private companion object {
        const val TAG = "EdgeCam"
        const val FRAMES = 8
        const val INSTRUCTION = "Cover the rear cameras completely, in a dark room."
    }
}

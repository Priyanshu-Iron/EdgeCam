package com.edgecam.camera.probe.tests

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.util.Log
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.TestResult
import com.edgecam.core.probe.ProbeTest

/**
 * Captures what `ois_check.py` needs to tell whether the lens stabilises (spec 4.7): three 30-frame RAW bursts, handheld,
 * at the shortest frame duration, with the gyro logged, for the default request and for a request for OIS mode on
 * although it is not advertised. The verdict comes from the PC.
 */
class OisCaptureTest(private val env: ProbeEnvironment) : ProbeTest {
    override val name = ProbeTestNames.OIS
    override val timeoutMs = 180_000L

    override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
        awaitSetup(INSTRUCTION)
        val characteristics = env.dumper.characteristics(cameraId)
        val focalLength = checkNotNull(characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()) {
            "no focal length"
        }
        val physicalWidth = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)) { "no physical size" }.width
        val pixelArrayWidth = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)) { "no pixel array size" }.width
        val focalLengthPx = focalLengthPx(focalLength.toDouble(), physicalWidth.toDouble(), pixelArrayWidth)

        val format = rawFormat(env, cameraId)
        val map = checkNotNull(characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)) { "no stream configuration map" }
        val size = checkNotNull(map.getOutputSizes(format)?.maxByOrNull { it.width.toLong() * it.height }) { "no RAW size" }
        val minFrameDurationNs = map.getOutputMinFrameDuration(format, size)
        val exposureRange = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)) { "no exposure range" }
        val isoRange = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)) { "no ISO range" }
        val exposureNs = oisExposureNs(exposureRange.lower, exposureRange.upper)
        val iso = meterIso(PatchMeter(env, cameraId), exposureNs, isoRange.lower, isoRange.upper)
        Log.i(TAG, "ois: ${size.width}x${size.height}, exposure $exposureNs ns, ISO $iso, frame duration $minFrameDurationNs ns, focal length $focalLengthPx px")

        val base = CaptureSettings(
            cameraId = cameraId,
            frameCount = FRAMES,
            format = format,
            size = size,
            manual = true,
            exposureTimeNs = exposureNs,
            iso = iso,
            frameDurationNs = maxOf(minFrameDurationNs, exposureNs),
            withPreview = false,
            persist = true,
        )
        val default = List(BURSTS) { burst(base, "default", oisOn = false) }
        // The verdict comes from the default bursts; OIS mode on is not advertised, so the HAL may refuse the request.
        val (oisOn, oisOnError) = burstsCatching(BURSTS) { burst(base, "oisOnRequested", oisOn = true) }
        if (oisOnError != null) Log.w(TAG, "ois oisOnRequested failed after ${oisOn.size} bursts", oisOnError)
        return oisResult(default, oisOn, focalLengthPx, oisOnError)
    }

    /** One saved burst, tagged with its configuration; returns its folder name. Nothing of the burst is kept in memory. */
    private suspend fun burst(base: CaptureSettings, config: String, oisOn: Boolean): String {
        val settings = base.copy(
            requestExtras = { builder ->
                if (oisOn) builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
            },
            extraTagsForManifest = mapOf(CONFIG_TAG to config),
        )
        val folder = env.capturer.capture(settings).folder ?: error("burst not saved")
        Log.i(TAG, "ois $config: ${folder.name}")
        return folder.name
    }

    /** Single-frame metering at [exposureNs] until the patch is 30 to 50% of the range; returns the ISO of the last frame metered. */
    private suspend fun meterIso(meter: PatchMeter, exposureNs: Long, lower: Int, upper: Int): Int {
        var iso = lower
        repeat(MAX_METERING_STEPS) {
            val reading = meter.read(exposureNs, iso, 1).single()
            val range = reading.whiteLevel - reading.blackLevels.average()
            val signal = meter.signal(reading)
            val next = isoForTarget(iso, signal, FLAT_TARGET_FRACTION * range, lower, upper)
            if (flatInRange(signal / range) || next == iso) return iso
            iso = next
        }
        return iso
    }

    private companion object {
        const val TAG = "EdgeCam"
        const val FRAMES = 30
        const val BURSTS = 3
        const val MAX_METERING_STEPS = 4
        const val CONFIG_TAG = "oisConfig"
        const val INSTRUCTION =
            "Hold the phone in one hand, as you would to take a photo, aimed at a textured subject at least 2 m away in good light. " +
                "Hold it there until this test finishes."
    }
}

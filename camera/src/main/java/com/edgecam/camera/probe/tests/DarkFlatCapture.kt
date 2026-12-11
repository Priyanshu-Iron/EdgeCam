package com.edgecam.camera.probe.tests

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.core.stats.Plane
import com.edgecam.core.stats.RawFrame
import com.edgecam.core.stats.RawStats

/** A saved burst of manual frames at one exposure and ISO, reduced to what the dark and flat measurements need. */
internal class CapturedSet(
    /** The metered centre patch's four colour planes, per frame in delivery order. */
    val frames: List<List<Plane>>,
    val blackLevels: List<Double>,
    val whiteLevel: Int,
    val noiseProfile: List<Pair<Double, Double>>,
    val burstFolder: String,
    /** Corner-to-centre ratios per plane of the first frame, when asked for. */
    val cornerToCentre: List<Double>?,
)

internal const val PATCH_PIXELS = 512

/**
 * Saves [frames] RAW frames at [exposureNs] and [iso] (frame duration equal to the exposure, no preview, HAL noise
 * reduction, edge enhancement and hot pixel correction off) as a burst and reads the centre patch of each. Black
 * levels, white level and noise profile come from the first frame's result. A missing result or an unsaved burst throws
 * IllegalStateException (the runner records inconclusive: it says nothing about the camera's processing); camera failures
 * propagate as CameraFailure.
 */
internal suspend fun captureSavedSet(
    env: ProbeEnvironment,
    meter: PatchMeter,
    cameraId: String,
    exposureNs: Long,
    iso: Int,
    frames: Int,
    withShading: Boolean = false,
): CapturedSet {
    val characteristics = env.dumper.characteristics(cameraId)
    val settings = CaptureSettings(
        cameraId = cameraId,
        frameCount = frames,
        format = rawFormat(env, cameraId),
        manual = true,
        exposureTimeNs = exposureNs,
        iso = iso,
        frameDurationNs = exposureNs,
        withPreview = false,
        persist = true,
    )
    val planes = arrayOfNulls<List<Plane>>(frames)
    val results = arrayOfNulls<TotalCaptureResult>(frames)
    var shading: List<Double>? = null
    val burst = env.capturer.capture(settings) { index, frame: RawFrame, result ->
        if (index !in 0 until frames) return@capture
        val (x, y) = RawStats.centreOrigin(frame.width, frame.height, PATCH_PIXELS)
        planes[index] = RawStats.patchPlanes(frame, x, y, PATCH_PIXELS, PATCH_PIXELS)
        results[index] = result
        if (withShading && index == 0 && result != null) {
            shading = cornerToCentreRatios(frame, meter.blackLevels(characteristics, result), PATCH_PIXELS)
        }
    }
    val first = results[0]
    if (first == null || planes.any { it == null }) error("frame metadata missing")
    val folder = burst.folder ?: error("burst not saved")
    return CapturedSet(
        frames = planes.map { checkNotNull(it) },
        blackLevels = meter.blackLevels(characteristics, first),
        whiteLevel = first.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)) { "no white level" },
        noiseProfile = first.get(CaptureResult.SENSOR_NOISE_PROFILE)?.map { it.first to it.second }.orEmpty(),
        burstFolder = folder.name,
        cornerToCentre = shading,
    )
}

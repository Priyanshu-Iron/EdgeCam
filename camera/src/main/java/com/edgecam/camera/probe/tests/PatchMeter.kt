package com.edgecam.camera.probe.tests

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.core.probe.ProbeFailure
import com.edgecam.core.stats.Plane
import com.edgecam.core.stats.RawStats
import java.util.concurrent.ConcurrentLinkedQueue

/** Captures frames with manual settings and returns per-frame patch statistics. Shared by Tasks 12 and 13. */
class PatchMeter(private val env: ProbeEnvironment, private val cameraId: String) {
    /** One frame's central patch: plane means, black levels and planes in `RawStats.patchPlanes` order. */
    data class Reading(
        val reportedExposureNs: Long,
        val timestampNs: Long,
        val planeMeans: List<Double>,
        val blackLevels: List<Double>,
        val whiteLevel: Int,
        val planes: List<Plane>,
        val result: TotalCaptureResult,
    )

    /**
     * Captures [frames] frames at [exposureNs] and [iso] (frame duration equal to the exposure, no preview, nothing
     * saved), in timestamp order. [configure] may change the settings further. A frame whose capture result is
     * missing or lacks its exposure time or timestamp is not usable; fewer usable frames than requested throws
     * ProbeFailure "frame metadata missing". Camera failures propagate as CameraFailure.
     */
    suspend fun read(
        exposureNs: Long,
        iso: Int,
        frames: Int,
        configure: CaptureSettings.() -> CaptureSettings = { this },
    ): List<Reading> {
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
            persist = false,
        ).configure()
        val readings = ConcurrentLinkedQueue<Reading>()
        env.capturer.capture(settings) { _, frame, result ->
            val reported = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val timestamp = result?.get(CaptureResult.SENSOR_TIMESTAMP)
            if (result == null || reported == null || timestamp == null) return@capture
            val (x, y) = RawStats.centreOrigin(frame.width, frame.height, PATCH_SIZE)
            val planes = RawStats.patchPlanes(frame, x, y, PATCH_SIZE, PATCH_SIZE)
            readings += Reading(
                reportedExposureNs = reported,
                timestampNs = timestamp,
                planeMeans = planes.map { RawStats.mean(it) },
                blackLevels = blackLevels(characteristics, result),
                whiteLevel = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
                    ?: checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)) { "no white level" },
                planes = planes,
                result = result,
            )
        }
        if (readings.size < frames) throw ProbeFailure(null, "frame metadata missing")
        return readings.sortedBy { it.timestampNs }
    }

    /** Mean over planes of (plane mean - black level), in DN. */
    fun signal(reading: Reading): Double =
        reading.planeMeans.indices.sumOf { reading.planeMeans[it] - reading.blackLevels[it] } / reading.planeMeans.size

    /**
     * Per-plane black levels in `RawStats.patchPlanes` order (CFA positions (0,0), (0,1), (1,0), (1,1)): the result's
     * dynamic black level when present, else the static pattern. The patch origin is even, so positions in the patch
     * are positions in the sensor's pattern.
     */
    internal fun blackLevels(characteristics: CameraCharacteristics, result: TotalCaptureResult): List<Double> {
        result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.takeIf { it.size == 4 }?.let { dynamic ->
            return dynamic.map { it.toDouble() }
        }
        val pattern = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)) { "no black level" }
        return (0 until 4).map { position -> pattern.getOffsetForIndex(position % 2, position / 2).toDouble() }
    }

    private companion object {
        const val PATCH_SIZE = 512
    }
}

package com.edgecam.camera.hdr

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.util.Size
import com.edgecam.core.hdr.SensorLimits

/** Exposure limits from CameraCharacteristics at run time (no device values in code). */
object SensorLimitsReader {
    /**
     * Exposure and sensitivity ranges, the RAW_SENSOR minimum frame duration at [rawSize], and the post-RAW boost range.
     * The boost counts as supported only if CONTROL_POST_RAW_SENSITIVITY_BOOST is also an available request key.
     * Throws IllegalStateException when a range or the frame duration is missing.
     */
    fun read(c: CameraCharacteristics, rawSize: Size): SensorLimits {
        val exposure = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val minFrame = map?.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, rawSize) ?: 0L
        val boost = c.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)
        val boostKey = c.availableCaptureRequestKeys.contains(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST)
        return limits(
            exposure?.let { it.lower to it.upper },
            iso?.let { it.lower to it.upper },
            minFrame,
            boost?.let { it.lower to it.upper },
            boostKey,
        )
    }

    /** The Camera2-free part of [read]. Without a boost range, the boost range is 100..100 and unsupported. */
    internal fun limits(
        exposure: Pair<Long, Long>?,
        iso: Pair<Int, Int>?,
        rawMinFrameDurationNs: Long,
        boost: Pair<Int, Int>?,
        boostKeyAvailable: Boolean,
    ): SensorLimits {
        checkNotNull(exposure) { "camera has no SENSOR_INFO_EXPOSURE_TIME_RANGE" }
        checkNotNull(iso) { "camera has no SENSOR_INFO_SENSITIVITY_RANGE" }
        check(rawMinFrameDurationNs > 0) { "camera has no RAW_SENSOR minimum frame duration for the RAW size" }
        return SensorLimits(
            exposureMinNs = exposure.first,
            exposureMaxNs = exposure.second,
            isoMin = iso.first,
            isoMax = iso.second,
            rawMinFrameDurationNs = rawMinFrameDurationNs,
            boostSupported = boost != null && boostKeyAvailable,
            boostMin = boost?.first ?: NO_BOOST,
            boostMax = boost?.second ?: NO_BOOST,
        )
    }

    /** CONTROL_POST_RAW_SENSITIVITY_BOOST's unit: 100 is no boost. */
    private const val NO_BOOST = 100
}

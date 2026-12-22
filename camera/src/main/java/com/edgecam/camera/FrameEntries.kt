package com.edgecam.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Rational
import com.edgecam.core.FrameEntry

object FrameEntries {
    /**
     * The manifest entry for one frame: black and white levels from [characteristics], everything else from [result]
     * (null fields when the result is missing).
     */
    fun fromResult(
        characteristics: CameraCharacteristics,
        result: TotalCaptureResult?,
        timestampNs: Long,
        file: String?,
        complete: Boolean,
        dropped: Boolean,
        shadingFile: String?,
        vendorTags: Map<String, String>,
        bracketRole: String? = null,
    ): FrameEntry {
        val r = result
        return FrameEntry(
            file = file,
            complete = complete,
            dropped = dropped,
            sensorTimestampNs = timestampNs,
            exposureTimeNs = r?.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            iso = r?.get(CaptureResult.SENSOR_SENSITIVITY),
            frameDurationNs = r?.get(CaptureResult.SENSOR_FRAME_DURATION),
            focusDistanceDioptres = r?.get(CaptureResult.LENS_FOCUS_DISTANCE),
            lensAperture = r?.get(CaptureResult.LENS_APERTURE),
            lensState = r?.get(CaptureResult.LENS_STATE),
            noiseProfile = r?.get(CaptureResult.SENSOR_NOISE_PROFILE)?.flatMap { listOf(it.first, it.second) },
            blackLevel = characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { pattern ->
                IntArray(4).also { pattern.copyTo(it, 0) }.toList()
            },
            dynamicBlackLevel = r?.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.toList(),
            whiteLevel = characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL),
            dynamicWhiteLevel = r?.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL),
            colorGains = r?.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let {
                listOf(it.red, it.greenEven, it.greenOdd, it.blue)
            },
            colorTransform = r?.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { transform ->
                arrayOfNulls<Rational>(9).also { transform.copyElements(it, 0) }.map { it!!.toFloat() }
            },
            neutralPoint = r?.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.map { it.toFloat() },
            shadingFile = shadingFile,
            rollingShutterSkewNs = r?.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
            aeState = r?.get(CaptureResult.CONTROL_AE_STATE),
            awbState = r?.get(CaptureResult.CONTROL_AWB_STATE),
            afState = r?.get(CaptureResult.CONTROL_AF_STATE),
            oisMode = r?.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE),
            vendorTags = vendorTags,
            bracketRole = bracketRole,
        )
    }
}

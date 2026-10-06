package com.edgecam.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult

object VendorTags {
    const val MOTO_EXPOSURE_RANGE = "com.lenovo.moto.sensor.info.exposureTimeRange" // long[2]
    const val MOTO_IS_MOTCAMERA2 = "com.lenovo.moto.clientapp.is_motcamera2" // byte
    const val QTI_SELECT_PRIORITY = "org.codeaurora.qcamera3.iso_exp_priority.select_priority" // int; 1 = exposure-time priority
    const val QTI_USE_ISO_EXP_PRIORITY = "org.codeaurora.qcamera3.iso_exp_priority.use_iso_exp_priority" // long; exposure time in ns under that priority
    const val QTI_ENABLE_SHDR = "org.codeaurora.qcamera3.sessionParameters.EnableSHDR" // int
    const val QTI_IN_SENSOR_SHDR = "org.codeaurora.qcamera3.sessionParameters.inSensorSHDRMode" // byte
    const val QTI_ENABLE_HDR_DCG = "org.codeaurora.qcamera3.sessionParameters.EnableHDRDCGMode" // int
    const val QTI_NUM_HDR_EXPOSURE = "org.codeaurora.qcamera3.sessionParameters.numHDRexposure" // int

    /** The value of the named vendor characteristic, or null if absent or unreadable. */
    fun <T> characteristic(c: CameraCharacteristics, name: String, type: Class<T>): T? = try {
        c.get(CameraCharacteristics.Key(name, type))
    } catch (e: Exception) {
        null
    }

    fun hasRequestKey(c: CameraCharacteristics, name: String): Boolean =
        c.availableCaptureRequestKeys.any { it.name == name }

    fun hasSessionKey(c: CameraCharacteristics, name: String): Boolean =
        c.availableSessionKeys.orEmpty().any { it.name == name }

    /** Returns false, leaving the builder unchanged, if the key is not listed for this camera. */
    fun <T> setIfAvailable(
        c: CameraCharacteristics,
        builder: CaptureRequest.Builder,
        name: String,
        type: Class<T>,
        value: T,
    ): Boolean {
        if (!hasRequestKey(c, name) && !hasSessionKey(c, name)) return false
        builder.set(CaptureRequest.Key(name, type), value)
        return true
    }

    /** Vendor result keys whose names start with one of [prefixes], values as JSON text. */
    fun resultTags(result: CaptureResult, prefixes: List<String>): Map<String, String> =
        result.keys
            .filter { key -> prefixes.any { key.name.startsWith(it) } }
            .associate { key -> key.name to ValueJson.toJson(result.get(key)).toString() }
}

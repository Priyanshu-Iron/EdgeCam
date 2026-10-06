package com.edgecam.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.util.Log
import android.util.Rational
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** One vendor tag known to this phone's camera HAL: full name and element type (byte, int32, float, int64, double, rational). */
data class VendorTagInfo(val name: String, val type: String)

object VendorTags {
    private const val CATALOG_ASSET = "vendor_tags.json"

    const val MOTO_EXPOSURE_RANGE = "com.lenovo.moto.sensor.info.exposureTimeRange" // long[2]
    const val MOTO_IS_MOTCAMERA2 = "com.lenovo.moto.clientapp.is_motcamera2" // byte
    const val MOTO_CURRENT_MODE = "com.lenovo.moto.clientapp.current_mode" // int32; only 4 (stock Pro mode) may be set
    const val MOTO_IS_PRO_MODE = "com.lenovo.moto.clientapp.is_pro_mode" // byte
    const val MOTO_EXP_PRI = "com.lenovo.moto.control.exp_pri" // int64; exposure time in ns (stock Pro mode)
    const val MOTO_ISO_PRI = "com.lenovo.moto.control.iso_pri" // int64; ISO (stock Pro mode)
    const val QTI_SELECT_PRIORITY = "org.codeaurora.qcamera3.iso_exp_priority.select_priority" // int; 1 = exposure-time priority
    const val QTI_USE_ISO_EXP_PRIORITY = "org.codeaurora.qcamera3.iso_exp_priority.use_iso_exp_priority" // long; exposure time in ns under that priority
    const val QTI_ENABLE_SHDR = "org.codeaurora.qcamera3.sessionParameters.EnableSHDR" // int
    const val QTI_IN_SENSOR_SHDR = "org.codeaurora.qcamera3.sessionParameters.inSensorSHDRMode" // byte
    const val QTI_ENABLE_HDR_DCG = "org.codeaurora.qcamera3.sessionParameters.EnableHDRDCGMode" // int
    const val QTI_NUM_HDR_EXPOSURE = "org.codeaurora.qcamera3.sessionParameters.numHDRexposure" // int

    private const val TAG = "EdgeCam"

    /** The value of the named vendor characteristic, or null if absent or unreadable (a failure is logged). */
    fun <T> characteristic(c: CameraCharacteristics, name: String, type: Class<T>): T? =
        characteristicOrError(c, name, type).getOrElse { e ->
            Log.w(TAG, "Reading vendor characteristic $name failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }

    /** Like [characteristic] but returns the failure, so callers can tell "absent" (success, null) from "read failed". */
    fun <T> characteristicOrError(c: CameraCharacteristics, name: String, type: Class<T>): Result<T?> =
        runCatching { c.get(CameraCharacteristics.Key(name, type)) }

    /** The vendor tags generated from the phone's own `dumpsys media.camera` output (assets/vendor_tags.json). */
    fun catalog(context: Context): List<VendorTagInfo> {
        val text = context.assets.open(CATALOG_ASSET).bufferedReader().use { it.readText() }
        return Json.parseToJsonElement(text).jsonArray.map {
            val entry = it.jsonObject
            VendorTagInfo(entry.getValue("name").jsonPrimitive.content, entry.getValue("type").jsonPrimitive.content)
        }
    }

    /** The Java class that Camera2 needs to read [info], or null for an unknown type. */
    fun keyClass(info: VendorTagInfo): Class<*>? = when (info.type) {
        "byte" -> ByteArray::class.java
        "int32" -> IntArray::class.java
        "float" -> FloatArray::class.java
        "int64" -> LongArray::class.java
        "double" -> DoubleArray::class.java
        "rational" -> Array<Rational>::class.java
        else -> null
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

    /**
     * Sets the named key whether or not this camera lists it (this phone's key lists omit keys the HAL may still
     * accept). Returns false, leaving the builder unchanged, if the framework rejects the name or the value's type.
     */
    fun <T> trySet(builder: CaptureRequest.Builder, name: String, type: Class<T>, value: T): Boolean =
        try {
            builder.set(CaptureRequest.Key(name, type), value)
            true
        } catch (e: Exception) {
            Log.i(TAG, "Setting $name as ${type.simpleName} rejected: ${e.javaClass.simpleName}: ${e.message}")
            false
        }

    /**
     * Reads [catalog] entries whose names start with one of [prefixes] from [result] by name (this phone omits
     * vendor keys from `CaptureResult.getKeys()`). Returns the tags that held a value, as JSON text; a value with
     * more than [MAX_RESULT_ELEMENTS] elements is recorded as `"<N values>"`. Pass the returned names back as the
     * catalog for later frames of the same burst to read only those.
     */
    fun resultTagsByName(result: CaptureResult, catalog: List<VendorTagInfo>, prefixes: List<String>): Map<String, String> {
        val values = sortedMapOf<String, String>()
        for (info in catalog) {
            if (prefixes.none { info.name.startsWith(it) }) continue
            @Suppress("UNCHECKED_CAST")
            val type = keyClass(info) as Class<Any>? ?: continue
            val value = try {
                result.get(CaptureResult.Key(info.name, type))
            } catch (e: Exception) {
                null
            } ?: continue
            val size = java.lang.reflect.Array.getLength(value)
            values[info.name] = if (size > MAX_RESULT_ELEMENTS) "<$size values>" else ValueJson.toJson(value).toString()
        }
        return values
    }

    const val MAX_RESULT_ELEMENTS = 64

    /** Vendor result keys whose names start with one of [prefixes], values as JSON text. */
    fun resultTags(result: CaptureResult, prefixes: List<String>): Map<String, String> =
        result.keys
            .filter { key -> prefixes.any { key.name.startsWith(it) } }
            .associate { key -> key.name to ValueJson.toJson(result.get(key)).toString() }
}

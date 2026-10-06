package com.edgecam.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Size
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class CharacteristicsDumper(private val manager: CameraManager) {
    /** [CameraManager.getCameraIdList] plus any physical IDs of logical cameras, de-duplicated. */
    fun cameraIds(): List<String> {
        val ids = manager.cameraIdList.toList()
        val physical = ids.flatMap { characteristics(it).physicalCameraIds }
        return (ids + physical).distinct()
    }

    fun characteristics(cameraId: String): CameraCharacteristics = manager.getCameraCharacteristics(cameraId)

    /** Every key by name, plus "_requestKeys", "_resultKeys" and "_sessionKeys" (lists of names). */
    fun dump(cameraId: String): JsonObject {
        val c = characteristics(cameraId)
        val entries = c.keys.sortedBy { it.name }.associate { key ->
            val json = try {
                ValueJson.toJson(c.get(key))
            } catch (e: Exception) {
                JsonPrimitive("<unreadable: ${e.javaClass.simpleName}>")
            }
            key.name to json
        }
        return JsonObject(
            entries + mapOf(
                "_requestKeys" to names(c.availableCaptureRequestKeys.map { it.name }),
                "_resultKeys" to names(c.availableCaptureResultKeys.map { it.name }),
                "_sessionKeys" to names(c.availableSessionKeys.orEmpty().map { it.name }),
            ),
        )
    }

    /** The items in spec section 3, in that order, as label and display text. */
    fun summary(cameraId: String): List<Pair<String, String>> {
        val c = characteristics(cameraId)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val maxResMap = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
        val keyNames = c.keys.map { it.name }
        val allKeyNames = keyNames + c.availableCaptureRequestKeys.map { it.name } +
            c.availableSessionKeys.orEmpty().map { it.name }
        val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR).orEmpty()
        val rawMaxRes = maxResMap?.getOutputSizes(ImageFormat.RAW_SENSOR).orEmpty()
        val rows = mutableListOf<Pair<String, String>>()
        rows += "Hardware level" to hardwareLevel(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))
        rows += "Capabilities" to c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.joinToString { capability(it) }.orNone()
        rows += "RAW sizes" to if (rawSizes.isEmpty() && rawMaxRes.isEmpty()) {
            NONE
        } else {
            sizesText(rawSizes) + if (rawMaxRes.isEmpty()) "" else "; maximum resolution mode: ${sizesText(rawMaxRes)}"
        }
        rows += "Bit depth" to c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)?.let { white ->
            "${32 - Integer.numberOfLeadingZeros(white)} bits (white level $white)"
        }.orNone()
        rows += "Exposure range" to c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
            "${it.lower} ns to ${it.upper} ns (${it.upper / 1e9} s)"
        }.orNone()
        VendorTags.characteristic(c, VendorTags.MOTO_EXPOSURE_RANGE, LongArray::class.java)?.let {
            rows += "Exposure range (vendor key)" to "${it.getOrNull(0)} ns to ${it.getOrNull(1)} ns"
        }
        rows += "ISO range" to c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?.let { "${it.lower} to ${it.upper}" }.orNone()
        rows += "Max analog sensitivity" to c.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)?.toString().orNone()
        rows += "RAW min frame duration" to rawSizes.maxByOrNull { it.width.toLong() * it.height }?.let { size ->
            "${map?.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, size)} ns at ${size.width}x${size.height}"
        }.orNone()
        rows += "Black level" to c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let {
            val levels = IntArray(4)
            it.copyTo(levels, 0)
            levels.joinToString(", ")
        }.orNone()
        rows += "Shading map size" to byName(c, "android.lens.info.shadingMapSize").orNone()
        rows += "Colour matrices" to listOf(
            "Colour transform 1" to CameraCharacteristics.SENSOR_COLOR_TRANSFORM1,
            "Colour transform 2" to CameraCharacteristics.SENSOR_COLOR_TRANSFORM2,
            "Forward matrix 1" to CameraCharacteristics.SENSOR_FORWARD_MATRIX1,
            "Forward matrix 2" to CameraCharacteristics.SENSOR_FORWARD_MATRIX2,
            "Calibration transform 1" to CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1,
            "Calibration transform 2" to CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2,
        ).filter { (_, key) -> c.get(key) != null }.joinToString { it.first }.orNone()
        rows += "Focus calibration" to c.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)?.let {
            val name = when (it) {
                CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED -> "uncalibrated"
                CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "approximate"
                CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "calibrated"
                else -> "unknown ($it)"
            }
            c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                ?.let { d -> "$name, minimum focus distance $d dioptres" } ?: name
        }.orNone()
        rows += "OIS modes" to c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.joinToString {
            when (it) {
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF -> "off"
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON -> "on"
                else -> "unknown ($it)"
            }
        }.orNone()
        rows += "Ultra HDR (JPEG_R)" to map?.getOutputSizes(ImageFormat.JPEG_R).orEmpty().let {
            if (it.isEmpty()) NONE else sizesText(it)
        }
        rows += "Maximum-resolution keys" to keyNames.filter { it.contains("MaximumResolution") }.joinToString().orNone()
        rows += "Quad CFA keys" to matching(allKeyNames, "quadcfa", "quad_cfa", "remosaic")
        rows += "In-sensor HDR keys" to matching(allKeyNames, "shdr", "insensorhdr")
        rows += "Dual gain keys" to matching(allKeyNames, "dcg", "dualgain")
        return rows
    }

    private fun names(list: List<String>): JsonElement = JsonArray(list.sorted().map { JsonPrimitive(it) })

    private fun byName(c: CameraCharacteristics, name: String): String? {
        val key = c.keys.firstOrNull { it.name == name } ?: return null
        return try {
            ValueJson.toJson(c.get(key)).toString()
        } catch (e: Exception) {
            "<unreadable: ${e.javaClass.simpleName}>"
        }
    }

    private fun matching(names: List<String>, vararg fragments: String): String =
        names.filter { name -> fragments.any { name.contains(it, ignoreCase = true) } }
            .distinct().joinToString().orNone()

    private fun sizesText(sizes: Array<out Size>): String =
        sizes.sortedByDescending { it.width.toLong() * it.height }.joinToString { "${it.width}x${it.height}" }

    private fun String?.orNone(): String = if (isNullOrEmpty()) NONE else this

    private fun hardwareLevel(level: Int?): String = when (level) {
        null -> NONE
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "unknown ($level)"
    }

    private fun capability(value: Int): String = CAPABILITY_NAMES[value] ?: "unknown ($value)"

    private companion object {
        const val NONE = "not advertised"

        val CAPABILITY_NAMES = mapOf(
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE to "BACKWARD_COMPATIBLE",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR to "MANUAL_SENSOR",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING to "MANUAL_POST_PROCESSING",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW to "RAW",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING to "PRIVATE_REPROCESSING",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS to "READ_SENSOR_SETTINGS",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE to "BURST_CAPTURE",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING to "YUV_REPROCESSING",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT to "DEPTH_OUTPUT",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO to "CONSTRAINED_HIGH_SPEED_VIDEO",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING to "MOTION_TRACKING",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA to "LOGICAL_MULTI_CAMERA",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME to "MONOCHROME",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA to "SECURE_IMAGE_DATA",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA to "SYSTEM_CAMERA",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_OFFLINE_PROCESSING to "OFFLINE_PROCESSING",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR to "ULTRA_HIGH_RESOLUTION_SENSOR",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_REMOSAIC_REPROCESSING to "REMOSAIC_REPROCESSING",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT to "DYNAMIC_RANGE_TEN_BIT",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE to "STREAM_USE_CASE",
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_COLOR_SPACE_PROFILES to "COLOR_SPACE_PROFILES",
        )
    }
}

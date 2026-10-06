package com.edgecam.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Log
import android.util.Size
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class CharacteristicsDumper(
    private val manager: CameraManager,
    private val vendorCatalog: List<VendorTagInfo> = emptyList(),
) {
    private val listedIds: List<String> get() = manager.cameraIdList.toList()

    /** Candidate IDs "0" to "9" that the system does not list but whose characteristics can still be read. */
    private val hiddenIds: List<String> by lazy {
        val listed = listedIds
        HIDDEN_ID_CANDIDATES.filter { it !in listed }.filter { id ->
            try {
                manager.getCameraCharacteristics(id)
                true
            } catch (e: Exception) {
                Log.i(TAG, "Hidden camera ID $id does not answer: ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }
    }

    fun hiddenCameraIds(): List<String> = hiddenIds

    /** Listed IDs, then the physical IDs of logical cameras, then hidden IDs that still answer; de-duplicated. */
    fun cameraIds(): List<String> {
        val listed = listedIds
        val physical = listed.flatMap { characteristics(it).physicalCameraIds }
        return (listed + physical + hiddenIds).distinct()
    }

    fun characteristics(cameraId: String): CameraCharacteristics = manager.getCameraCharacteristics(cameraId)

    /**
     * Every key by name, the vendor catalog entries that returned a value, plus "_listed", "_vendorKeysTried",
     * "_vendorKeysRead", "_requestKeys", "_resultKeys" and "_sessionKeys".
     */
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
        val vendor = readVendorKeys(c).filterKeys { it !in entries }.toSortedMap()
        return JsonObject(
            entries + vendor.mapValues { ValueJson.toJson(it.value) } + mapOf(
                "_listed" to JsonPrimitive(cameraId in listedIds),
                "_vendorKeysTried" to JsonPrimitive(vendorCatalog.size),
                "_vendorKeysRead" to JsonPrimitive(vendor.size),
                "_requestKeys" to names(c.availableCaptureRequestKeys.map { it.name }),
                "_resultKeys" to names(c.availableCaptureResultKeys.map { it.name }),
                "_sessionKeys" to names(c.availableSessionKeys.orEmpty().map { it.name }),
            ),
        )
    }

    /**
     * The items in spec section 3, in that order, as label and display text. Each row is read in its own guard and
     * shows the value, "not advertised", or "could not read: <exception>".
     */
    fun summary(cameraId: String): List<Pair<String, String>> {
        val c = characteristics(cameraId)
        val rows = mutableListOf<Pair<String, String>>()
        fun row(label: String, read: () -> String?) {
            rows += label to try {
                read().takeUnless { it.isNullOrEmpty() } ?: NOT_ADVERTISED
            } catch (e: Exception) {
                "could not read: ${e.javaClass.simpleName}"
            }
        }
        val map = guarded { c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) }
        val maxResMap = guarded { c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION) }
        val vendor = guarded { readVendorKeys(c) }.getOrNull().orEmpty()
        val allKeyNames = guarded {
            c.keys.map { it.name } + c.availableCaptureRequestKeys.map { it.name } +
                c.availableSessionKeys.orEmpty().map { it.name } + vendor.keys
        }

        row("Listed by the system") {
            if (cameraId in listedIds) "yes" else "no (hidden ID that still answers)"
        }
        row("Hardware level") { hardwareLevel(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) }
        row("Capabilities") { c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.joinToString { capability(it) } }
        row("RAW sizes") {
            val raw = map.getOrThrow()?.getOutputSizes(ImageFormat.RAW_SENSOR).orEmpty()
            val rawMax = maxResMap.getOrThrow()?.getOutputSizes(ImageFormat.RAW_SENSOR).orEmpty()
            if (raw.isEmpty() && rawMax.isEmpty()) {
                null
            } else {
                sizesText(raw) + if (rawMax.isEmpty()) "" else "; maximum resolution mode: ${sizesText(rawMax)}"
            }
        }
        row("Bit depth") {
            c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)?.let { white ->
                "${32 - Integer.numberOfLeadingZeros(white)} bits (white level $white)"
            }
        }
        row("Exposure range") {
            c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
                "${it.lower} ns to ${it.upper} ns (${it.upper / 1e9} s)"
            }
        }
        val vendorExposure = (vendor[VendorTags.MOTO_EXPOSURE_RANGE] as? LongArray)?.let { Result.success(it) }
            ?: VendorTags.characteristicOrError(c, VendorTags.MOTO_EXPOSURE_RANGE, LongArray::class.java)
        if (vendorExposure.isFailure || vendorExposure.getOrNull() != null) {
            row("Exposure range (vendor key)") {
                vendorExposure.getOrThrow()?.let { "${it.getOrNull(0)} ns to ${it.getOrNull(1)} ns" }
            }
        }
        row("ISO range") { c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { "${it.lower} to ${it.upper}" } }
        row("Max analog sensitivity") { c.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)?.toString() }
        row("RAW min frame duration") {
            val m = map.getOrThrow()
            m?.getOutputSizes(ImageFormat.RAW_SENSOR).orEmpty().maxByOrNull { it.width.toLong() * it.height }?.let { size ->
                "${m!!.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, size)} ns at ${size.width}x${size.height}"
            }
        }
        row("Black level") {
            c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let {
                val levels = IntArray(4)
                it.copyTo(levels, 0)
                levels.joinToString(", ")
            }
        }
        row("Shading map size") { "not available through the public API" }
        row("Colour matrices") {
            listOf(
                "Colour transform 1" to CameraCharacteristics.SENSOR_COLOR_TRANSFORM1,
                "Colour transform 2" to CameraCharacteristics.SENSOR_COLOR_TRANSFORM2,
                "Forward matrix 1" to CameraCharacteristics.SENSOR_FORWARD_MATRIX1,
                "Forward matrix 2" to CameraCharacteristics.SENSOR_FORWARD_MATRIX2,
                "Calibration transform 1" to CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1,
                "Calibration transform 2" to CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2,
            ).filter { (_, key) -> c.get(key) != null }.joinToString { it.first }
        }
        row("Focus calibration") {
            c.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)?.let {
                val name = when (it) {
                    CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED -> "uncalibrated"
                    CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "approximate"
                    CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "calibrated"
                    else -> "unknown ($it)"
                }
                c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                    ?.let { d -> "$name, minimum focus distance $d dioptres" } ?: name
            }
        }
        row("OIS modes") {
            c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.joinToString {
                when (it) {
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF -> "off"
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON -> "on"
                    else -> "unknown ($it)"
                }
            }
        }
        row("Ultra HDR (JPEG_R)") { map.getOrThrow()?.getOutputSizes(ImageFormat.JPEG_R)?.let { sizesText(it) } }
        row("Maximum-resolution keys") {
            c.keys.map { it.name }.filter { it.contains("MaximumResolution") }.joinToString()
        }
        row("Quad CFA keys") { matching(allKeyNames.getOrThrow(), vendor, "quadcfa", "quad_cfa", "remosaic") }
        row("In-sensor HDR keys") { matching(allKeyNames.getOrThrow(), vendor, "shdr", "insensorhdr") }
        row("Dual gain keys") { matching(allKeyNames.getOrThrow(), vendor, "dcg", "dualgain") }
        return rows
    }

    private fun <T> guarded(block: () -> T): Result<T> = runCatching(block)

    /** Catalog entries that returned a value for [c]. A failed lookup is expected (most tags are not on every camera) and silent. */
    private fun readVendorKeys(c: CameraCharacteristics): Map<String, Any> {
        val values = mutableMapOf<String, Any>()
        for (info in vendorCatalog) {
            @Suppress("UNCHECKED_CAST")
            val type = VendorTags.keyClass(info) as Class<Any>? ?: continue
            VendorTags.characteristicOrError(c, info.name, type).getOrNull()?.let { values[info.name] = it }
        }
        return values
    }

    private fun names(list: List<String>): JsonElement = JsonArray(list.sorted().map { JsonPrimitive(it) })

    private fun matching(names: List<String>, vendor: Map<String, Any>, vararg fragments: String): String =
        names.filter { name -> fragments.any { name.contains(it, ignoreCase = true) } }.distinct().joinToString { name ->
            vendor[name]?.let { "$name=${ValueJson.toJson(it)}" } ?: name
        }

    private fun sizesText(sizes: Array<out Size>): String =
        sizes.sortedByDescending { it.width.toLong() * it.height }.joinToString { "${it.width}x${it.height}" }

    private fun hardwareLevel(level: Int?): String? = when (level) {
        null -> null
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "unknown ($level)"
    }

    private fun capability(value: Int): String = CAPABILITY_NAMES[value] ?: "unknown ($value)"

    private companion object {
        const val TAG = "EdgeCam"
        const val NOT_ADVERTISED = "not advertised"
        val HIDDEN_ID_CANDIDATES = (0..9).map { it.toString() }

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

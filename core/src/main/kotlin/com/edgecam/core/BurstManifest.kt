package com.edgecam.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class GyroSample(val timestampNs: Long, val x: Float, val y: Float, val z: Float)

@Serializable
data class TemperatureSample(val timestampNs: Long, val source: String, val value: Float)

@Serializable
data class RequestedSettings(
    val frameCount: Int,
    val manual: Boolean,
    val exposureTimeNs: Long? = null,
    val iso: Int? = null,
    val frameDurationNs: Long? = null,
    val hotPixelMode: Int = 0,
    val extraTags: Map<String, String> = emptyMap(),
)

@Serializable
data class FrameEntry(
    val file: String?,
    val complete: Boolean,
    val dropped: Boolean,
    val sensorTimestampNs: Long,
    val exposureTimeNs: Long? = null,
    val iso: Int? = null,
    val frameDurationNs: Long? = null,
    val focusDistanceDioptres: Float? = null,
    val lensState: Int? = null,
    val noiseProfile: List<Double>? = null,
    val blackLevel: List<Int>? = null,
    val dynamicBlackLevel: List<Float>? = null,
    val whiteLevel: Int? = null,
    val dynamicWhiteLevel: Int? = null,
    val colorGains: List<Float>? = null,
    val colorTransform: List<Float>? = null,
    val neutralPoint: List<Float>? = null,
    val shadingFile: String? = null,
    val rollingShutterSkewNs: Long? = null,
    val aeState: Int? = null,
    val awbState: Int? = null,
    val afState: Int? = null,
    val oisMode: Int? = null,
    val vendorTags: Map<String, String> = emptyMap(),
    val bracketRole: String? = null,
    val lensAperture: Float? = null,
)

/** Metadata for one RAW burst (`burst.json`). `captureFormat` is RAW16 or RAW10; `cfa` is RGGB, GRBG, GBRG or BGGR. */
@Serializable
data class BurstManifest(
    val schemaVersion: Int = 1,
    val appVersion: String,
    val model: String,
    val buildFingerprint: String,
    val cameraId: String,
    val captureFormat: String,
    val width: Int,
    val height: Int,
    val cfa: String,
    val requested: RequestedSettings,
    val profileGeneratedAt: String? = null,
    val frames: List<FrameEntry>,
    val gyro: List<GyroSample>,
    val temperatures: List<TemperatureSample>,
)

object BurstManifestJson {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    fun encode(m: BurstManifest): String = json.encodeToString(BurstManifest.serializer(), m)

    fun decode(text: String): BurstManifest = json.decodeFromString(BurstManifest.serializer(), text)
}

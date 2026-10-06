package com.edgecam.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

@Serializable
enum class Verdict {
    @SerialName("works") WORKS,
    @SerialName("does_not_work") DOES_NOT_WORK,
    @SerialName("inconclusive") INCONCLUSIVE,
}

@Serializable
enum class VerdictSource {
    @SerialName("phone") PHONE,
    @SerialName("pc") PC,
}

@Serializable
data class TestResult(
    val verdict: Verdict,
    val source: VerdictSource = VerdictSource.PHONE,
    val reason: String? = null,
    val evidence: JsonObject = JsonObject(emptyMap()),
    val configuration: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class CameraProfile(
    val advertised: JsonObject,
    val tests: Map<String, TestResult> = emptyMap(),
)

@Serializable
data class DeviceProfile(
    val schemaVersion: Int = 1,
    val generatedAt: String,
    val appVersion: String,
    val model: String,
    val buildFingerprint: String,
    val apiLevel: Int,
    val cameras: Map<String, CameraProfile>,
    val thermalSources: Map<String, Boolean> = emptyMap(),
)

@Serializable
data class ProfileOverrides(
    val buildFingerprint: String,
    val cameras: Map<String, Map<String, TestResult>>,
)

object ProbeTestNames {
    const val LONG_EXPOSURE = "longExposure"
    const val FULL_RES_RAW = "fullResRaw"
    const val FULL_RES_RAW_DETAIL = "fullResRawDetail"
    const val IN_SENSOR_HDR = "inSensorHdr"
    const val BURST_RATE = "burstRate"
    const val RAW_IS_CLEAN = "rawIsClean"
    const val HAL_HOT_PIXEL = "halHotPixelCorrection"
    const val OIS = "ois"
    const val TEMPERATURE_ACCESS = "temperatureAccess"
    const val CLOCK_CHECK = "clockCheck"
}

object DeviceProfileJson {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    fun encode(profile: DeviceProfile): String = json.encodeToString(DeviceProfile.serializer(), profile)

    fun decode(text: String): DeviceProfile = json.decodeFromString(DeviceProfile.serializer(), text)

    fun decodeOverrides(text: String): ProfileOverrides = json.decodeFromString(ProfileOverrides.serializer(), text)

    /** Override results replace same-named tests with source forced to PC. Returns profile unchanged if fingerprints differ. */
    fun merge(profile: DeviceProfile, overrides: ProfileOverrides): DeviceProfile {
        if (overrides.buildFingerprint != profile.buildFingerprint) return profile
        val cameras = profile.cameras.mapValues { (id, camera) ->
            val replacements = overrides.cameras[id].orEmpty().mapValues { (_, r) -> r.copy(source = VerdictSource.PC) }
            camera.copy(tests = camera.tests + replacements)
        }
        return profile.copy(cameras = cameras)
    }

    fun needsReprobe(profile: DeviceProfile, currentFingerprint: String): Boolean =
        profile.buildFingerprint != currentFingerprint
}

package com.edgecam.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BurstManifestTest {
    private fun sample() = BurstManifest(
        appVersion = "0.1", model = "m", buildFingerprint = "fp", cameraId = "0",
        captureFormat = "RAW16", width = 4, height = 2, cfa = "RGGB",
        requested = RequestedSettings(frameCount = 2, manual = true, exposureTimeNs = 1000L, iso = 100),
        frames = listOf(
            FrameEntry(file = null, complete = false, dropped = false, sensorTimestampNs = 1L),
            FrameEntry(
                file = "frame_01.dng", complete = true, dropped = true, sensorTimestampNs = 2L,
                exposureTimeNs = 1000L, iso = 100, noiseProfile = listOf(1.0, 2.0), blackLevel = listOf(64, 64, 64, 64),
                colorGains = listOf(1f, 2f, 2f, 1f), shadingFile = "shading_01.bin", vendorTags = mapOf("current_mode" to "x"),
            ),
        ),
        gyro = listOf(GyroSample(1L, 0.1f, 0.2f, 0.3f), GyroSample(2L, 0.4f, 0.5f, 0.6f)),
        temperatures = listOf(TemperatureSample(1L, "battery", 30.5f)),
    )

    @Test
    fun roundTrip_preservesEveryField() {
        val original = sample()
        assertEquals(original, BurstManifestJson.decode(BurstManifestJson.encode(original)))
    }

    @Test
    fun encode_writesSchemaVersionAndNulls() {
        val text = BurstManifestJson.encode(sample())
        assertTrue("\"schemaVersion\": 1" in text)
        assertTrue("\"profileGeneratedAt\": null" in text)
    }

    @Test
    fun decode_ignoresUnknownFields() {
        val text = BurstManifestJson.encode(sample()).replaceFirst("{", "{\"futureField\": 1,")
        assertEquals(sample(), BurstManifestJson.decode(text))
    }

    @Test
    fun bracketRole_roundTripsAndDefaultsNull() {
        val m = sample()
        val withRole = m.copy(frames = m.frames.map { it.copy(bracketRole = "long") })
        assertEquals(withRole, BurstManifestJson.decode(BurstManifestJson.encode(withRole)))
        val old = BurstManifestJson.encode(m).replace(Regex(",\\s*\"bracketRole\": null"), "")
        assertTrue("bracketRole" !in old)
        assertEquals(null, BurstManifestJson.decode(old).frames[0].bracketRole)
    }

    @Test
    fun lensAperture_roundTripsAndDefaultsNull() {
        val m = sample()
        val with = m.copy(frames = m.frames.map { it.copy(lensAperture = 1.8f) })
        assertEquals(with, BurstManifestJson.decode(BurstManifestJson.encode(with)))
        val old = BurstManifestJson.encode(m).replace(Regex(",\\s*\"lensAperture\": null"), "")
        assertTrue("lensAperture" !in old)
        assertEquals(null, BurstManifestJson.decode(old).frames[0].lensAperture)
    }
}

package com.edgecam.core.night

import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.SensorLimits
import java.io.File
import kotlinx.serialization.json.*
import kotlin.test.*

class BurstStyleTest {
    private val limits = SensorLimits(100_000, 249_986_056, 100, 25600, 33_333_333, false, 100, 100)
    private val exposure = ExposurePart(100_000_000, 800)
    private val base = NightPlan(exposure, 6, exposure.exposureNs, 600_000_000, true, false, false, 1.0,
        exposure.product, MotionEstimate(1.0, MotionSource.GYRO, true, null, null, 1.0, 0.0), exposure, 33_333_333, 100, false)

    @Test fun exposureAndDurationRespectHardware() {
        val sr = BurstStyle.SUPER_RES.adapt(base, limits, NightSettings())
        assertEquals(8, sr.frames)
        assertEquals(16_666_667, sr.frame.exposureNs)
        assertEquals(4800, sr.frame.iso)
        assertEquals(8 * limits.rawMinFrameDurationNs, sr.captureNs)
        val sky = BurstStyle.ASTRO.adapt(base, limits, NightSettings())
        assertEquals(12, sky.frames)
        assertEquals(limits.exposureMaxNs, sky.frame.exposureNs)
        assertEquals(160, sky.frame.iso)
        assertEquals(12 * limits.exposureMaxNs, sky.captureNs)
        assertEquals(4, BurstStyle.ASTRO.adapt(base, limits, NightSettings(maxFrames = 4)).frames)
    }

    @Test fun androidMatchesCliPresets() {
        for ((style, name) in listOf(BurstStyle.SUPER_RES to "superres", BurstStyle.ASTRO to "astro")) {
            val expected = Json.parseToJsonElement(File("../pipeline/params/$name.json").readText()).jsonObject
            val actual = Json.parseToJsonElement(style.params(NightSettings(keepRaw = true), true)).jsonObject
            expected.forEach { (key, value) -> assertEquals(value, actual[key], key) }
            assertEquals(false, actual.getValue("produceLinear").jsonPrimitive.boolean)
        }
    }

    @Test fun manualNightTuningIsBounded() {
        val s = NightSettings(sharpeningPercent = 90, shadowColorSmoothing = -1)
        val finish = Json.parseToJsonElement(BurstStyle.NIGHT.params(s, false)).jsonObject.getValue("finish").jsonObject
        assertEquals(0.6, finish.getValue("sharpenAmount").jsonPrimitive.double)
        assertEquals(0, finish.getValue("night").jsonObject.getValue("chromaSigma").jsonPrimitive.int)
    }
}

package com.edgecam.core.hdr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HdrMeteringTest {
    private val limits = SensorLimits(18_500, 250_000_000, 100, 25_600, 33_333_333, true, 100, 3_199)
    private val cur = ExposurePart(10_000_000, 100)

    @Test
    fun evenLight() {
        val p = HdrMetering(limits).plan(MeteringStats(0.5, 0.0, 0.06), cur, true)
        assertEquals(ExposurePart(17_000_000, 100), p.base)
        assertNull(p.long)
        assertEquals(118, p.previewBoost)
        assertFalse(p.viewfinderDarker)
        assertFalse(p.exposureLimited)
    }

    @Test
    fun brightWindow() {
        val p = HdrMetering(limits).plan(MeteringStats(1.0, 0.05, 0.03), cur, true)
        assertEquals(ExposurePart(5_000_000, 100), p.base)
        assertEquals(ExposurePart(40_000_000, 100), p.long)
        assertEquals(40_000_000L, p.longFrameDurationNs)
        assertEquals(33_333_333L, p.frameDurationNs)
        assertEquals(800, p.previewBoost)
        assertEquals(3.0, p.underexposureStops, 1e-9)
    }

    @Test
    fun darkRoom() {
        val p = HdrMetering(limits).plan(MeteringStats(0.01, 0.0, 0.001), ExposurePart(33_333_333, 6_400), true)
        assertEquals(ExposurePart(33_333_333, 25_600), p.base)
        assertTrue(p.exposureLimited)
        assertEquals(ExposurePart(66_666_666, 25_600), p.long)
        assertEquals(66_666_666L, p.longFrameDurationNs)
        assertEquals(3000, p.previewBoost)
    }

    @Test
    fun noBracket() {
        assertNull(HdrMetering(limits).plan(MeteringStats(1.0, 0.05, 0.03), cur, false).long)
    }

    @Test
    fun boostUnsupported() {
        val m = HdrMetering(limits.copy(boostSupported = false))
        val p = m.plan(MeteringStats(1.0, 0.05, 0.03), cur, true)
        assertEquals(100, p.previewBoost)
        assertTrue(p.viewfinderDarker)
    }

    @Test
    fun boostUnsupportedEvenLightIsNotDarker() {
        // SensorLimitsReader reports boostMin = boostMax = 0 when the control is missing.
        val m = HdrMetering(limits.copy(boostSupported = false, boostMin = 0, boostMax = 0))
        val even = m.plan(MeteringStats(0.5, 0.0, 0.06), cur, true)
        assertEquals(100, even.previewBoost)
        assertFalse(even.viewfinderDarker)
        assertTrue(m.plan(MeteringStats(1.0, 0.05, 0.03), cur, true).viewfinderDarker)
    }

    @Test
    fun hysteresis() {
        val m = HdrMetering(limits)
        val current = m.plan(MeteringStats(0.5, 0.0, 0.06), cur, true)
        fun stats(stops: Double) = MeteringStats(0.85 / Math.pow(2.0, stops), 0.0, 0.06)
        assertNull(m.update(stats(0.16), current, true, 10_000_000_000, 9_000_000_000))
        assertNull(m.update(stats(0.61), current, true, 10_300_000_000, 10_000_000_000))
        assertNotNull(m.update(stats(0.61), current, true, 10_600_000_000, 10_000_000_000))
    }
}

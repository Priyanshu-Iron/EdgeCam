package com.edgecam.core.hdr

import com.edgecam.core.night.MotionEstimate
import com.edgecam.core.night.MotionSource
import com.edgecam.core.night.NightPlanner
import kotlin.test.Test
import kotlin.test.assertEquals

class AntiBandingTest {
    /** The Edge 70 preview that showed moving bands: 33.32 ms is 3.33 light pulses at 50 Hz. */
    private val preview = ExposurePart(33_322_225, 11_817)
    private val limits = SensorLimits(18_500, 250_000_000, 100, 25_600, 33_333_333, true, 100, 3_199)
    private val darkRoom = MeteringStats(0.01, 0.0, 0.002)
    private val atMaxIso = ExposurePart(33_333_333, 6_400)

    @Test
    fun integratesWholePulsesAndCompensatesIso() {
        assertEquals(ExposurePart(30_000_000, 13_126), preview.antiBanding(50, limits))
        assertEquals(ExposurePart(25_000_000, 120), ExposurePart(30_000_000, 100).antiBanding(60, limits))
    }

    @Test
    fun thirtyFpsAlreadyFitsSixtyHertz() = assertEquals(preview, preview.antiBanding(60, limits))

    @Test
    fun offAndUnknownFrequenciesChangeNothing() {
        assertEquals(preview, preview.antiBanding(0, limits))
        assertEquals(preview, preview.antiBanding(7, limits))
    }

    @Test
    fun exposuresShorterThanOnePulseStay() {
        val daylight = ExposurePart(3_000_000, 100)
        assertEquals(daylight, daylight.antiBanding(50, limits))
    }

    @Test
    fun hdrPlanUsesWholePulsesAndKeepsBrightness() {
        val plain = HdrMetering(limits).plan(darkRoom, atMaxIso, true)
        val p = HdrMetering(limits, lightingHz = 50).plan(darkRoom, atMaxIso, true)
        assertEquals(ExposurePart(30_000_000, 25_600), p.base)
        assertEquals(ExposurePart(60_000_000, 25_600), p.long)
        // ISO is at its limit, so the preview boost makes up the shorter exposure.
        assertEquals(plain.base.product * plain.previewBoost, p.base.product * p.previewBoost, plain.base.product)
    }

    @Test
    fun nightViewfinderUsesWholePulsesAndKeepsBrightness() {
        val motion = MotionEstimate(25.0, MotionSource.FLOW, false, 25.0, 25.0, null, 1.0)
        val stats = MeteringStats(0.3, 0.0, 0.01)
        val current = ExposurePart(33_333_333, 3_200)
        val plain = NightPlanner(limits).plan(stats, current, motion)
        val p = NightPlanner(limits, lightingHz = 50).plan(stats, current, motion)
        assertEquals(ExposurePart(30_000_000, 25_600), p.viewfinder)
        assertEquals(plain.viewfinder.product * plain.previewBoost, p.viewfinder.product * p.previewBoost, plain.viewfinder.product)
        assertEquals(plain.frame, p.frame)
        assertEquals(plain.frames, p.frames)
    }
}

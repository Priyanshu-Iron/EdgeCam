package com.edgecam.core.night

import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.MeteringStats
import com.edgecam.core.hdr.SensorLimits
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NightPlannerTest {
    private val limits = SensorLimits(18_500, 250_000_000, 100, 25_600, 33_333_333, true, 100, 3_199)
    private val planner = NightPlanner(limits)
    private fun motion(speed: Double, still: Boolean) = MotionEstimate(speed, MotionSource.FLOW, still, speed, speed, null, 1.0)
    private val street get() = planner.plan(MeteringStats(0.3, 0.0, 0.01), ExposurePart(33_333_333, 3_200), motion(25.0, false))
    private val dark get() = planner.plan(MeteringStats(0.05, 0.0, 0.002), ExposurePart(33_333_333, 25_600), motion(2.0, true))

    @Test fun handheldStreet() {
        val p = street
        assertEquals(ExposurePart(120_000_000, 5_333), p.frame)
        assertEquals(12, p.frames)
        assertEquals(120_000_000, p.frameDurationNs)
        assertEquals(1_440_000_000, p.captureNs)
        assertTrue(p.motionLimited); assertFalse(p.exposureLimited); assertFalse(p.tripod)
        assertEquals(2.0, p.deficit, 1e-9)
        assertEquals(ExposurePart(33_333_333, 25_600), p.viewfinder)
        assertEquals(150, p.previewBoost)
        assertFalse(p.viewfinderDarker)
    }

    @Test fun tripodDark() {
        val p = dark
        assertEquals(ExposurePart(250_000_000, 25_600), p.frame)
        assertTrue(p.exposureLimited); assertFalse(p.motionLimited); assertTrue(p.tripod)
        assertEquals(8.0, p.deficit, 1e-6)
        assertEquals(15, p.frames)
        assertEquals(3_750_000_000, p.captureNs)
        assertEquals(3_199, p.previewBoost)
        assertTrue(p.viewfinderDarker)
    }

    @Test fun dimInterior() {
        val p = planner.plan(MeteringStats(0.6, 0.0, 0.04), ExposurePart(10_000_000, 100), motion(40.0, false))
        assertEquals(ExposurePart(15_000_000, 100), p.frame)
        assertFalse(p.motionLimited)
        assertEquals(12, p.frames)
        assertEquals(33_333_333, p.frameDurationNs)
        assertEquals(399_999_996, p.captureNs)
        assertEquals(ExposurePart(30_000_000, 100), p.viewfinder)
        assertEquals(100, p.previewBoost)
    }

    @Test fun fastMotionDark() {
        val p = planner.plan(MeteringStats(0.05, 0.0, 0.002), ExposurePart(33_333_333, 25_600), motion(300.0, false))
        assertEquals(ExposurePart(10_000_000, 25_600), p.frame)
        assertTrue(p.motionLimited); assertTrue(p.exposureLimited)
        assertEquals(15, p.frames)
        assertEquals(499_999_995, p.captureNs)
    }

    @Test fun lightsClipped() {
        val p = planner.plan(MeteringStats(1.0, 0.05, 0.005), ExposurePart(33_333_333, 6_400), motion(20.0, false))
        assertEquals(ExposurePart(150_000_000, 17_067), p.frame)
        assertEquals(12, p.frames)
        assertEquals(1_800_000_000, p.captureNs)
        assertEquals(600, p.previewBoost)
    }

    @Test fun capsAndBudgets() {
        val stats = MeteringStats(0.05, 0.0, 0.002)
        val cur = ExposurePart(33_333_333, 25_600)
        assertEquals(9, planner.plan(stats, cur, motion(2.0, true), maxFrames = 9).frames)
        val short = NightPlanner(limits, NightTuning(tripodBudgetNs = 2_000_000_000))
        assertEquals(8, short.plan(stats, cur, motion(2.0, true)).frames)
        for (speed in listOf(0.1, 1.0, 10.0, 100.0)) for (still in listOf(true, false)) {
            assertTrue(planner.plan(stats, cur, motion(speed, still)).frame.exposureNs <= 250_000_000)
        }
    }

    @Test fun boostUnsupported() {
        val p = NightPlanner(limits.copy(boostSupported = false))
            .plan(MeteringStats(0.3, 0.0, 0.01), ExposurePart(33_333_333, 3_200), motion(25.0, false))
        assertEquals(100, p.previewBoost)
        assertTrue(p.viewfinderDarker)
    }

    @Test fun viewfinderHysteresis() {
        val cur = street
        fun withVf(factor: Double) = cur.copy(viewfinder = ExposurePart(cur.viewfinder.exposureNs, (cur.viewfinder.iso * factor).toInt()))
        val small = withVf(2.0.pow(0.2)); val big = withVf(2.0.pow(0.5))
        assertFalse(planner.viewfinderChanged(small, cur, 10_000_000_000, 0))
        assertFalse(planner.viewfinderChanged(big, cur, 300_000_000, 0))
        assertTrue(planner.viewfinderChanged(big, cur, 600_000_000, 0))
    }
}

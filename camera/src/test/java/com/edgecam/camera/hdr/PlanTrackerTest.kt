package com.edgecam.camera.hdr

import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.HdrMetering
import com.edgecam.core.hdr.HdrTuning
import com.edgecam.core.hdr.MeteringStats
import com.edgecam.core.hdr.SensorLimits
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

class PlanTrackerTest {
    // Fixture values (spec 6.1 worked examples); real limits come from CameraCharacteristics.
    private val limits = SensorLimits(18_500, 250_000_000, 100, 25_600, 33_333_333, true, 100, 3199)
    private val metering = HdrMetering(limits)
    private val evenLight = MeteringStats(p99Max = 0.5, clippedFraction = 0.0, geoMeanMid = 0.06)
    private val brightWindow = MeteringStats(p99Max = 1.0, clippedFraction = 0.05, geoMeanMid = 0.03)

    private fun tracker(bracket: Boolean = true) =
        PlanTracker(metering, PlanTracker.initialPlan(limits, HdrTuning()), bracket, HdrTuning())

    @Test
    fun initialPlan_startsAtTheInitialExposureCappedAtTheFrameDuration_andMinimumIso() {
        val p = PlanTracker.initialPlan(limits, HdrTuning())
        assertEquals(ExposurePart(10_000_000, 100), p.base)
        assertNull(p.long)
        assertEquals(33_333_333, p.frameDurationNs)
        assertEquals(100, p.previewBoost)
        assertFalse(p.viewfinderDarker)

        val fast = PlanTracker.initialPlan(limits.copy(rawMinFrameDurationNs = 5_000_000, boostMin = 200), HdrTuning())
        assertEquals(ExposurePart(5_000_000, 100), fast.base)
        assertEquals(200, fast.previewBoost)
        assertEquals(100, PlanTracker.initialPlan(limits.copy(boostSupported = false, boostMin = 300), HdrTuning()).previewBoost)
    }

    @Test
    fun firstMeteredFrame_isEveryNthMatchingFrame_andUsesPlan() {
        val t = tracker()
        var metered = 0
        repeat(3) { assertNull(t.onBaseFrame(10_000_000, 100, 0) { metered++; evenLight }) }
        assertNull(t.onBaseFrame(20_000_000, 100, 0) { metered++; evenLight }, "off-plan frames are not counted")
        assertEquals(0, metered)
        val next = assertNotNull(t.onBaseFrame(10_000_000, 100, 0) { metered++; evenLight })
        assertEquals(1, metered)
        assertEquals(metering.plan(evenLight, ExposurePart(10_000_000, 100), true), next)
        assertEquals(ExposurePart(17_000_000, 100), next.base)
        assertEquals(next, t.plan)
    }

    @Test
    fun laterFrames_goThroughUpdate_withItsHysteresis() {
        val t = tracker()
        repeat(4) { t.onBaseFrame(10_000_000, 100, 0) { evenLight } }
        val first = t.plan
        // 17 ms frames now; a bright window wants about 2.4 stops less, but only 400 ms have passed.
        repeat(4) { assertNull(t.onBaseFrame(17_000_000, 100, 400_000_000) { brightWindow }) }
        assertEquals(first, t.plan)
        repeat(3) { assertNull(t.onBaseFrame(17_000_000, 100, 600_000_000) { brightWindow }) }
        val next = assertNotNull(t.onBaseFrame(17_000_000, 100, 600_000_000) { brightWindow })
        assertEquals(metering.update(brightWindow, first, true, 600_000_000, 0), next)
        assertNotNull(next.long)
    }

    @Test
    fun force_freezesThePlan() {
        val t = tracker()
        val forced = PlanTracker.initialPlan(limits, HdrTuning()).copy(base = ExposurePart(5_000_000, 400))
        t.force(forced)
        repeat(8) { assertNull(t.onBaseFrame(5_000_000, 400, it * 1_000_000_000L) { error("metered a frozen plan") }) }
        assertEquals(forced, t.plan)
    }
}

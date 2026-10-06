package com.edgecam.camera.probe.tests

import com.edgecam.core.Verdict
import com.edgecam.core.verdicts.StepOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LongExposureOverallTest {
    private val base = 250L
    private val ladder = listOf(500L, 1_000L, 2_000L)

    private fun failed(name: String) =
        LadderSummary(name, base, StepOutcome(500L, Verdict.DOES_NOT_WORK, "frame spacing shorter than exposure"))

    private val aToD = listOf("A", "B", "C", "D").map { failed(it) }

    @Test
    fun allFailOutright_doesNotWork() {
        val out = overallLongExposure(base, ladder, aToD + failed("E"))
        assertEquals(Verdict.DOES_NOT_WORK, out.verdict)
        assertEquals(base, out.maxWorkingExposureNs)
        assertEquals("A", out.bestConfiguration)
        assertFalse(out.limitedByScene)
    }

    @Test
    fun aToDFail_eInconclusiveAtFirstStep_inconclusiveWithItsReason() {
        val e = LadderSummary("E", base, StepOutcome(500L, Verdict.INCONCLUSIVE, "scene too bright"))
        val out = overallLongExposure(base, ladder, aToD + e)
        assertEquals(Verdict.INCONCLUSIVE, out.verdict)
        assertEquals("E: scene too bright", out.reason)
        assertEquals(base, out.maxWorkingExposureNs)
    }

    @Test
    fun severalInconclusive_reasonIsTheLastConfigurations() {
        val c = LadderSummary("C", base, StepOutcome(500L, Verdict.INCONCLUSIVE, "scene too dark"))
        val e = LadderSummary("E", base, StepOutcome(500L, Verdict.INCONCLUSIVE, "frame metadata missing"))
        val out = overallLongExposure(base, ladder, listOf(failed("A"), c, e))
        assertEquals(Verdict.INCONCLUSIVE, out.verdict)
        assertEquals("E: frame metadata missing", out.reason)
    }

    @Test
    fun eWorksToHalfSecondThenInconclusive_worksLimitedByScene() {
        val e = LadderSummary("E", 500L, StepOutcome(1_000L, Verdict.INCONCLUSIVE, "scene too bright"))
        val out = overallLongExposure(base, ladder, aToD + e)
        assertEquals(Verdict.WORKS, out.verdict)
        assertEquals(500L, out.maxWorkingExposureNs)
        assertEquals("E", out.bestConfiguration)
        assertTrue(out.limitedByScene)
    }

    @Test
    fun configurationReachingTheTop_worksNotLimited() {
        val a = LadderSummary("A", 2_000L, StepOutcome(2_000L, Verdict.WORKS, null))
        val out = overallLongExposure(base, ladder, listOf(a))
        assertEquals(Verdict.WORKS, out.verdict)
        assertEquals(2_000L, out.maxWorkingExposureNs)
        assertEquals("A", out.bestConfiguration)
        assertFalse(out.limitedByScene)
    }

    @Test
    fun bestIsFirstConfigurationReachingTheMaximum() {
        val b = LadderSummary("B", 500L, StepOutcome(1_000L, Verdict.DOES_NOT_WORK, "signal did not scale with exposure"))
        val e = LadderSummary("E", 500L, StepOutcome(1_000L, Verdict.INCONCLUSIVE, "scene too bright"))
        val out = overallLongExposure(base, ladder, listOf(failed("A"), b, e))
        assertEquals("B", out.bestConfiguration)
        assertFalse(out.limitedByScene)
    }

    @Test
    fun emptyLadder_inconclusive() {
        val out = overallLongExposure(base, emptyList(), listOf(LadderSummary("A", base, null)))
        assertEquals(Verdict.INCONCLUSIVE, out.verdict)
    }
}

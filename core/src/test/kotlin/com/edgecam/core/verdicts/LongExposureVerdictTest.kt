package com.edgecam.core.verdicts

import com.edgecam.core.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class LongExposureVerdictTest {
    private val base = 250_000_000L
    private fun s(n: Int): Long = base shl n

    private fun step(
        t: Long,
        reported: Long = t,
        gap: Long = t,
        ratio: Double = 2.0,
        ref: Double = 100.0,
        frac: Double = 0.3,
    ) = ExposureStep(
        requestedNs = t,
        reportedNs = reported,
        frameGapNs = gap,
        signal = ref * ratio,
        referenceNs = t / 2,
        referenceSignal = ref,
        patchMeanFractionOfWhite = frac,
    )

    private fun single(step: ExposureStep): StepOutcome =
        LongExposureVerdict.evaluate(base, listOf(step)).steps.single()

    @Test
    fun allStepsScale_maxIsLongest() {
        val out = LongExposureVerdict.evaluate(base, (1..7).map { step(s(it)) })
        assertEquals(7, out.steps.size)
        out.steps.forEach {
            assertEquals(Verdict.WORKS, it.verdict)
            assertNull(it.reason)
        }
        assertEquals(s(7), out.maxWorkingExposureNs)
    }

    @Test
    fun halClampsSilently_fails() {
        val out = LongExposureVerdict.evaluate(base, listOf(step(s(1), ratio = 1.0)))
        assertEquals(Verdict.DOES_NOT_WORK, out.steps[0].verdict)
        assertEquals("signal did not scale with exposure", out.steps[0].reason)
        assertEquals(base, out.maxWorkingExposureNs)
    }

    @Test
    fun signalTolerance_bothSides() {
        assertEquals(Verdict.WORKS, single(step(s(1), ratio = 2.28)).verdict)
        assertEquals(Verdict.DOES_NOT_WORK, single(step(s(1), ratio = 2.32)).verdict)
        assertEquals(Verdict.WORKS, single(step(s(1), ratio = 1.72)).verdict)
        assertEquals(Verdict.DOES_NOT_WORK, single(step(s(1), ratio = 1.68)).verdict)
    }

    @Test
    fun reportedExposureTolerance_bothSides() {
        val t = s(1)
        assertEquals(Verdict.WORKS, single(step(t, reported = (t * 1.04).toLong())).verdict)
        val bad = single(step(t, reported = (t * 0.94).toLong()))
        assertEquals(Verdict.DOES_NOT_WORK, bad.verdict)
        assertEquals("reported exposure differs from request", bad.reason)
    }

    @Test
    fun frameGap_bothSides() {
        val t = s(1)
        assertEquals(Verdict.WORKS, single(step(t, gap = (t * 0.96).toLong())).verdict)
        val bad = single(step(t, gap = (t * 0.94).toLong()))
        assertEquals(Verdict.DOES_NOT_WORK, bad.verdict)
        assertEquals("frame spacing shorter than exposure", bad.reason)
    }

    @Test
    fun saturatedPatch_isInconclusive() {
        val r = single(step(s(1), frac = 0.85))
        assertEquals(Verdict.INCONCLUSIVE, r.verdict)
        assertEquals("scene too bright", r.reason)
    }

    @Test
    fun weakReference_isInconclusive() {
        val r = single(step(s(1), ref = 10.0))
        assertEquals(Verdict.INCONCLUSIVE, r.verdict)
        assertEquals("scene too dark", r.reason)
    }

    @Test
    fun laterStepsCannotWorkAfterAFailure() {
        val out = LongExposureVerdict.evaluate(base, listOf(step(s(1), ratio = 1.0), step(s(2))))
        assertEquals(Verdict.DOES_NOT_WORK, out.steps[1].verdict)
        assertEquals("shorter step did not work", out.steps[1].reason)
        assertEquals(base, out.maxWorkingExposureNs)
    }

    @Test
    fun inconclusiveStepDoesNotExtendMax() {
        val out = LongExposureVerdict.evaluate(
            base,
            listOf(step(s(1)), step(s(2), frac = 0.9), step(s(3))),
        )
        assertEquals(Verdict.WORKS, out.steps[0].verdict)
        assertEquals(Verdict.INCONCLUSIVE, out.steps[1].verdict)
        assertEquals(Verdict.INCONCLUSIVE, out.steps[2].verdict)
        assertEquals("shorter step did not work", out.steps[2].reason)
        assertEquals(s(1), out.maxWorkingExposureNs)
    }

    @Test
    fun nanSignal_neverWorks() {
        val good = step(s(1))
        val r = single(good.copy(signal = Double.NaN))
        assertNotEquals(Verdict.WORKS, r.verdict)
        assertEquals(Verdict.DOES_NOT_WORK, r.verdict)
        assertEquals("signal did not scale with exposure", r.reason)
    }

    @Test
    fun nanReferenceSignal_neverWorks() {
        val r = single(step(s(1)).copy(referenceSignal = Double.NaN))
        assertNotEquals(Verdict.WORKS, r.verdict)
        assertEquals(Verdict.INCONCLUSIVE, r.verdict)
        assertEquals("scene too dark", r.reason)
    }

    @Test
    fun descendingInput_isSortedAscendingAndPropagatesInExposureOrder() {
        val out = LongExposureVerdict.evaluate(
            base,
            listOf(step(s(3)), step(s(2)), step(s(1), ratio = 1.0)),
        )
        assertEquals(listOf(s(1), s(2), s(3)), out.steps.map { it.requestedNs })
        assertEquals(Verdict.DOES_NOT_WORK, out.steps[0].verdict)
        assertEquals("shorter step did not work", out.steps[1].reason)
        assertEquals("shorter step did not work", out.steps[2].reason)
        assertEquals(base, out.maxWorkingExposureNs)
    }

    private fun assertInvalidMeasurement(frac: Double) {
        val out = LongExposureVerdict.evaluate(base, listOf(step(s(1), frac = frac)))
        assertEquals(Verdict.INCONCLUSIVE, out.steps[0].verdict)
        assertEquals("measurement invalid", out.steps[0].reason)
        assertEquals(base, out.maxWorkingExposureNs)
    }

    @Test
    fun nanFraction_isInvalidMeasurement() {
        assertInvalidMeasurement(Double.NaN)
    }

    @Test
    fun negativeInfinityFraction_isInvalidMeasurement() {
        assertInvalidMeasurement(Double.NEGATIVE_INFINITY)
    }

    @Test
    fun negativeFraction_isInvalidMeasurement() {
        assertInvalidMeasurement(-0.1)
    }

    private fun withoutReported(step: ExposureStep): StepOutcome =
        LongExposureVerdict.evaluate(base, listOf(step), requireReportedExposure = false).steps.single()

    @Test
    fun reportedNotRequired_farReportedButGoodGapAndSignal_works() {
        val t = s(1)
        val r = withoutReported(step(t, reported = 16_666_667L))
        assertEquals(Verdict.WORKS, r.verdict)
        assertNull(r.reason)
    }

    @Test
    fun reportedNotRequired_shortGapStillFails() {
        val t = s(1)
        val r = withoutReported(step(t, reported = 16_666_667L, gap = (t * 0.94).toLong()))
        assertEquals(Verdict.DOES_NOT_WORK, r.verdict)
        assertEquals("frame spacing shorter than exposure", r.reason)
    }

    @Test
    fun reportedNotRequired_unscaledSignalStillFails() {
        val r = withoutReported(step(s(1), reported = 16_666_667L, ratio = 1.0))
        assertEquals(Verdict.DOES_NOT_WORK, r.verdict)
        assertEquals("signal did not scale with exposure", r.reason)
    }

    @Test
    fun reportedNotRequired_saturationAndDarknessStillComeFirst() {
        assertEquals("scene too bright", withoutReported(step(s(1), reported = 1L, frac = 0.85)).reason)
        assertEquals("scene too dark", withoutReported(step(s(1), reported = 1L, ref = 10.0)).reason)
    }

    @Test
    fun reportedRequiredByDefault() {
        val t = s(1)
        val far = step(t, reported = 16_666_667L)
        assertEquals("reported exposure differs from request", single(far).reason)
        assertEquals(
            "reported exposure differs from request",
            LongExposureVerdict.evaluate(base, listOf(far), requireReportedExposure = true).steps.single().reason,
        )
    }

    @Test
    fun zeroFraction_stillWorks() {
        assertEquals(Verdict.WORKS, single(step(s(1), frac = 0.0)).verdict)
    }
}

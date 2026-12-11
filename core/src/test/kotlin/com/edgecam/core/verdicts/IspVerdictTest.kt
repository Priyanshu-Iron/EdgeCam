package com.edgecam.core.verdicts

import com.edgecam.core.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IspVerdictTest {
    private fun clean(iso: Int, plane: Int) = IsoPlaneMeasurement(
        iso = iso, plane = plane, darkSignalDn = 0.5, varianceRatio = 1.0,
        corrH = 0.01, corrV = 0.01, emptyBinShare = 0.0, clippedBelowBlack = false,
    )

    private fun set(change: (IsoPlaneMeasurement) -> IsoPlaneMeasurement): List<IsoPlaneMeasurement> =
        listOf(100, 1600).flatMap { iso ->
            (0..3).map { plane ->
                val m = clean(iso, plane)
                if (iso == 1600 && plane == 2) change(m) else m
            }
        }

    private fun eval(change: (IsoPlaneMeasurement) -> IsoPlaneMeasurement) = IspVerdict.evaluate(set(change))

    private fun assertEmptyInconclusive(r: IspOutcome, reason: String) {
        assertEquals(Verdict.INCONCLUSIVE, r.verdict)
        assertEquals(reason, r.reason)
        assertEquals(emptyList(), r.denoisedIsos)
        assertEquals(emptyList(), r.sharpenedIsos)
        assertEquals(emptyList(), r.clippedIsos)
        assertNull(r.digitalGainFromIso)
    }

    @Test
    fun cleanSetWorks() {
        val r = eval { it }
        assertEquals(Verdict.WORKS, r.verdict)
        assertNull(r.reason)
        assertEquals(emptyList(), r.denoisedIsos)
        assertNull(r.digitalGainFromIso)
    }

    @Test
    fun lowVarianceRatioIsDenoised() {
        val r = eval { it.copy(varianceRatio = 0.69) }
        assertEquals(Verdict.DOES_NOT_WORK, r.verdict)
        assertEquals(listOf(1600), r.denoisedIsos)
        assertEquals("denoised", r.reason)
    }

    @Test
    fun varianceRatioAboveLimitWorks() {
        val r = eval { it.copy(varianceRatio = 0.71) }
        assertEquals(Verdict.WORKS, r.verdict)
        assertNull(r.reason)
    }

    @Test
    fun positiveCorrelationIsDenoised() {
        assertEquals(listOf(1600), eval { it.copy(corrH = 0.06) }.denoisedIsos)
        assertEquals(listOf(1600), eval { it.copy(corrV = 0.06) }.denoisedIsos)
    }

    @Test
    fun negativeCorrelationIsSharpened() {
        val r = eval { it.copy(corrV = -0.06) }
        assertEquals(Verdict.DOES_NOT_WORK, r.verdict)
        assertEquals(listOf(1600), r.sharpenedIsos)
        assertEquals("sharpened", r.reason)
    }

    @Test
    fun clippedBelowBlackIsReported() {
        val r = eval { it.copy(clippedBelowBlack = true) }
        assertEquals(Verdict.DOES_NOT_WORK, r.verdict)
        assertEquals(listOf(1600), r.clippedIsos)
        assertEquals("clipped below black", r.reason)
    }

    @Test
    fun reasonNamesEffectsInFixedOrder() {
        assertEquals(
            "denoised, sharpened, clipped below black",
            eval { it.copy(varianceRatio = 0.5, corrH = -0.06, clippedBelowBlack = true) }.reason,
        )
        assertEquals(
            "denoised, clipped below black",
            eval { it.copy(varianceRatio = 0.5, clippedBelowBlack = true) }.reason,
        )
    }

    @Test
    fun emptyBinsGiveDigitalGainWithoutChangingVerdict() {
        val r = eval { it.copy(emptyBinShare = 0.21) }
        assertEquals(Verdict.WORKS, r.verdict)
        assertEquals(1600, r.digitalGainFromIso)
    }

    @Test
    fun digitalGainIsLowestIsoWithEmptyBins() {
        val m = listOf(
            clean(1600, 0).copy(emptyBinShare = 0.5),
            clean(100, 0),
            clean(400, 0).copy(emptyBinShare = 0.3),
        )
        assertEquals(400, IspVerdict.evaluate(m).digitalGainFromIso)
    }

    @Test
    fun brightDarkFramesAreInconclusive() {
        assertEmptyInconclusive(eval { it.copy(darkSignalDn = 25.0) }, "dark frames are not dark")
    }

    @Test
    fun nonFiniteCorrelationOrVarianceIsDegenerate() {
        assertEmptyInconclusive(eval { it.copy(corrH = Double.NaN) }, "degenerate frames")
        assertEmptyInconclusive(eval { it.copy(corrV = Double.POSITIVE_INFINITY) }, "degenerate frames")
        assertEmptyInconclusive(eval { it.copy(varianceRatio = Double.NaN) }, "degenerate frames")
        assertEmptyInconclusive(eval { it.copy(varianceRatio = Double.NEGATIVE_INFINITY) }, "degenerate frames")
    }

    @Test
    fun nonFiniteDarkSignalOrEmptyBinShareIsMeasurementInvalid() {
        assertEmptyInconclusive(eval { it.copy(darkSignalDn = Double.NaN) }, "measurement invalid")
        assertEmptyInconclusive(eval { it.copy(emptyBinShare = Double.NaN) }, "measurement invalid")
        assertEmptyInconclusive(eval { it.copy(emptyBinShare = Double.POSITIVE_INFINITY) }, "measurement invalid")
    }

    @Test
    fun emptyListIsInconclusive() {
        assertEmptyInconclusive(IspVerdict.evaluate(emptyList()), "no measurements")
    }

    @Test
    fun missingFlatSetMakesAnOtherwiseCleanSetInconclusive() {
        val m = set { it }.map { if (it.iso == 1600) it.copy(varianceRatio = null) else it }
        val r = IspVerdict.evaluate(m)
        assertEquals(Verdict.INCONCLUSIVE, r.verdict)
        assertEquals("flat set out of range at ISO 1600", r.reason)
        assertEquals(listOf(1600), r.unmeasuredIsos)
    }

    @Test
    fun oneNullPlaneMakesItsIsoUnmeasured() {
        val r = eval { it.copy(varianceRatio = null) }
        assertEquals(Verdict.INCONCLUSIVE, r.verdict)
        assertEquals("flat set out of range at ISO 1600", r.reason)
    }

    @Test
    fun severalUnmeasuredIsosAreListedAscending() {
        val m = listOf(6400, 100, 1600).flatMap { iso ->
            (0..3).map { clean(iso, it).copy(varianceRatio = if (iso == 100) 1.0 else null) }
        }
        val r = IspVerdict.evaluate(m)
        assertEquals(Verdict.INCONCLUSIVE, r.verdict)
        assertEquals("flat set out of range at ISO 1600, 6400", r.reason)
        assertEquals(listOf(1600, 6400), r.unmeasuredIsos)
    }

    @Test
    fun effectsFoundElsewhereStillDoNotWorkWithUnmeasuredIsos() {
        val m = set { it }.map {
            when (it.iso) {
                1600 -> it.copy(varianceRatio = null)
                else -> it.copy(corrH = -0.2)
            }
        }
        val r = IspVerdict.evaluate(m)
        assertEquals(Verdict.DOES_NOT_WORK, r.verdict)
        assertEquals("sharpened", r.reason)
        assertEquals(listOf(1600), r.unmeasuredIsos)
    }

    @Test
    fun cleanSetHasNoUnmeasuredIsos() {
        assertEquals(emptyList(), eval { it }.unmeasuredIsos)
    }

    @Test
    fun isoListsAreAscendingWithoutDuplicates() {
        val m = listOf(1600, 100, 1600, 400).flatMap { iso ->
            (0..1).map { clean(iso, it).copy(varianceRatio = 0.5) }
        }
        assertEquals(listOf(100, 400, 1600), IspVerdict.evaluate(m).denoisedIsos)
    }

    @Test
    fun shadingAppliedThreshold() {
        assertTrue(IspVerdict.shadingApplied(0.9))
        assertFalse(IspVerdict.shadingApplied(0.89))
        assertFalse(IspVerdict.shadingApplied(Double.NaN))
    }
}

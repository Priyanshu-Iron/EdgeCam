package com.edgecam.core.verdicts

import com.edgecam.core.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals

class InSensorHdrVerdictTest {
    private fun eval(
        error: Int? = null,
        baseMean: Double = 100.0,
        mean: Double = 100.0,
        baseVar: Double = 50.0,
        variance: Double = 50.0,
        white: Boolean = false,
        vendor: Boolean = false,
    ) = InSensorHdrVerdict.evaluate(error, baseMean, mean, baseVar, variance, white, vendor)

    @Test
    fun errorCodeMeansSessionFailed() {
        assertEquals(Verdict.DOES_NOT_WORK to "session failed", eval(error = 3))
    }

    @Test
    fun errorCodeBeatsNonFiniteStats() {
        assertEquals(Verdict.DOES_NOT_WORK to "session failed", eval(error = 3, mean = Double.NaN, white = true))
    }

    @Test
    fun identicalStatsMeanNoEffect() {
        assertEquals(Verdict.DOES_NOT_WORK to "no effect", eval())
    }

    @Test
    fun meanChangeOverTenPercentWorks() {
        assertEquals(Verdict.WORKS to null, eval(mean = 111.0))
        assertEquals(Verdict.WORKS to null, eval(mean = 89.0))
    }

    @Test
    fun meanChangeUnderTenPercentIsNoEffect() {
        assertEquals(Verdict.DOES_NOT_WORK to "no effect", eval(mean = 109.0))
    }

    @Test
    fun varianceChangeAloneWorks() {
        assertEquals(Verdict.WORKS to null, eval(variance = 56.0))
    }

    @Test
    fun flagsAloneWork() {
        assertEquals(Verdict.WORKS to null, eval(white = true))
        assertEquals(Verdict.WORKS to null, eval(vendor = true))
    }

    private fun rep(
        error: Int? = null,
        m: Pair<Double, Double> = 100.0 to 100.0,
        mean: Double = 100.0,
        v: Pair<Double, Double> = 50.0 to 50.0,
        variance: Double = 50.0,
        white: Boolean = false,
        vendor: Boolean = false,
    ) = InSensorHdrVerdict.evaluateWithRepeatability(error, m, mean, v, variance, white, vendor)

    private val noEffect = Verdict.DOES_NOT_WORK to "no effect"
    private val works = Verdict.WORKS to null
    private val unrepeatable = Verdict.INCONCLUSIVE to "baseline not repeatable"
    private val invalid = Verdict.INCONCLUSIVE to "measurement invalid"

    @Test
    fun repeatability_errorCodeComesFirst() {
        assertEquals(Verdict.DOES_NOT_WORK to "session failed", rep(error = 3))
        assertEquals(Verdict.DOES_NOT_WORK to "session failed", rep(error = 3, mean = Double.NaN, m = 1.0 to 500.0))
    }

    @Test
    fun repeatability_nonFiniteIsInvalid_beforeRepeatability() {
        assertEquals(invalid, rep(mean = Double.NaN))
        assertEquals(invalid, rep(variance = Double.POSITIVE_INFINITY))
        assertEquals(invalid, rep(m = Double.NaN to 100.0))
        assertEquals(invalid, rep(m = 100.0 to Double.NaN))
        assertEquals(invalid, rep(v = Double.NaN to 50.0))
        assertEquals(invalid, rep(v = 50.0 to Double.NEGATIVE_INFINITY))
        assertEquals(invalid, rep(mean = Double.NaN, m = 100.0 to 200.0, white = true))
    }

    @Test
    fun repeatability_baselineMeansThreshold_bothSides() {
        assertEquals(unrepeatable, rep(m = 100.0 to 111.0, mean = 105.5))
        assertEquals(noEffect, rep(m = 100.0 to 110.0, mean = 105.0))
    }

    @Test
    fun repeatability_baselineVariancesThreshold_bothSides() {
        assertEquals(unrepeatable, rep(v = 50.0 to 56.0, variance = 53.0))
        assertEquals(noEffect, rep(v = 50.0 to 55.0, variance = 52.5))
    }

    @Test
    fun repeatability_unrepeatableBeatsFlags() {
        assertEquals(unrepeatable, rep(m = 100.0 to 150.0, white = true, vendor = true))
    }

    @Test
    fun repeatability_flagsWork() {
        assertEquals(works, rep(white = true))
        assertEquals(works, rep(vendor = true))
    }

    @Test
    fun repeatability_meanTenPercentFloor_bothSides() {
        assertEquals(works, rep(mean = 110.5))
        assertEquals(works, rep(mean = 89.5))
        assertEquals(noEffect, rep(mean = 109.5))
    }

    @Test
    fun repeatability_meanThreeTimesBaselineSpread_bothSides() {
        // Baselines 98 and 102: spread 4, threshold max(10, 12) = 12.
        assertEquals(noEffect, rep(m = 98.0 to 102.0, mean = 111.0))
        assertEquals(works, rep(m = 98.0 to 102.0, mean = 112.5))
    }

    @Test
    fun repeatability_varianceTenPercentFloor_bothSides() {
        assertEquals(works, rep(variance = 55.5))
        assertEquals(works, rep(variance = 44.5))
        assertEquals(noEffect, rep(variance = 54.5))
    }

    @Test
    fun repeatability_varianceThreeTimesBaselineSpread_bothSides() {
        // Baselines 49 and 51: spread 2, threshold max(5, 6) = 6.
        assertEquals(noEffect, rep(v = 49.0 to 51.0, variance = 55.5))
        assertEquals(works, rep(v = 49.0 to 51.0, variance = 56.5))
    }

    @Test
    fun repeatability_identicalIsNoEffect() {
        assertEquals(noEffect, rep())
    }

    @Test
    fun nonFiniteStatsAreInvalidEvenWithFlag() {
        val expected = Verdict.INCONCLUSIVE to "measurement invalid"
        assertEquals(expected, eval(mean = Double.NaN, white = true))
        assertEquals(expected, eval(baseMean = Double.NaN))
        assertEquals(expected, eval(baseVar = Double.POSITIVE_INFINITY))
        assertEquals(expected, eval(variance = Double.NaN))
    }
}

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

    @Test
    fun nonFiniteStatsAreInvalidEvenWithFlag() {
        val expected = Verdict.INCONCLUSIVE to "measurement invalid"
        assertEquals(expected, eval(mean = Double.NaN, white = true))
        assertEquals(expected, eval(baseMean = Double.NaN))
        assertEquals(expected, eval(baseVar = Double.POSITIVE_INFINITY))
        assertEquals(expected, eval(variance = Double.NaN))
    }
}

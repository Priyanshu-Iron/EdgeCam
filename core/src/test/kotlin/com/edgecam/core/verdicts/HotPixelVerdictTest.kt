package com.edgecam.core.verdicts

import com.edgecam.core.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HotPixelVerdictTest {
    private fun eval(off: Int, on: Int, dark: Double) = HotPixelVerdict.evaluate(off, on, dark)

    @Test
    fun correctedWhenAskedWorks() {
        assertEquals(Triple(Verdict.WORKS, HotPixelFinding.HAL_CORRECTS_WHEN_ASKED, null), eval(40, 10, 1.0))
    }

    @Test
    fun boundaryOfTwiceAndTwenty() {
        assertEquals(Verdict.WORKS, eval(20, 10, 1.0).first)
        assertEquals(Verdict.WORKS, eval(20, 0, 1.0).first)
        assertEquals(Verdict.INCONCLUSIVE, eval(19, 5, 1.0).first)
    }

    @Test
    fun similarCountsMeanNoDifference() {
        assertEquals(Triple(Verdict.DOES_NOT_WORK, HotPixelFinding.NO_DIFFERENCE, null), eval(40, 35, 1.0))
        assertEquals(Verdict.DOES_NOT_WORK, eval(50, 40, 1.0).first)
        assertEquals(Verdict.INCONCLUSIVE, eval(50, 39, 1.0).first)
    }

    @Test
    fun betweenThresholdsIsInconclusive() {
        assertEquals(
            Triple(Verdict.INCONCLUSIVE, HotPixelFinding.UNDETERMINED, "difference between thresholds"),
            eval(40, 25, 1.0),
        )
    }

    @Test
    fun fewHotPixelsCannotBeCompared() {
        assertEquals(
            Triple(Verdict.INCONCLUSIVE, HotPixelFinding.UNDETERMINED, "too few hot pixels to compare"),
            eval(5, 3, 1.0),
        )
    }

    @Test
    fun brightDarkFramesAreUndetermined() {
        assertEquals(
            Triple(Verdict.INCONCLUSIVE, HotPixelFinding.UNDETERMINED, "dark frames are not dark"),
            eval(40, 10, 30.0),
        )
    }

    @Test
    fun nonFiniteDarkSignalIsMeasurementInvalid() {
        val expected = Triple(Verdict.INCONCLUSIVE, HotPixelFinding.UNDETERMINED, "measurement invalid")
        assertEquals(expected, eval(40, 10, Double.NaN))
        assertEquals(expected, eval(40, 10, Double.POSITIVE_INFINITY))
    }

    @Test
    fun negativeCountsAreRejected() {
        assertFailsWith<IllegalArgumentException> { eval(-1, 0, 1.0) }
        assertFailsWith<IllegalArgumentException> { eval(0, -1, 1.0) }
    }

    @Test
    fun largeCountsDoNotOverflow() {
        assertEquals(Verdict.DOES_NOT_WORK, eval(Int.MAX_VALUE, Int.MAX_VALUE - 1, 1.0).first)
    }
}

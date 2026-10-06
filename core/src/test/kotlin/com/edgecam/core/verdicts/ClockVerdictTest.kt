package com.edgecam.core.verdicts

import com.edgecam.core.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals

class ClockVerdictTest {
    @Test
    fun withinOneSecondWorks() {
        assertEquals(Verdict.WORKS, ClockVerdict.evaluate(500_000_000L, -500_000_000L))
        assertEquals(Verdict.WORKS, ClockVerdict.evaluate(1_000_000_000L, -1_000_000_000L))
    }

    @Test
    fun overOneSecondDoesNotWork() {
        assertEquals(Verdict.DOES_NOT_WORK, ClockVerdict.evaluate(1_500_000_000L, 0L))
        assertEquals(Verdict.DOES_NOT_WORK, ClockVerdict.evaluate(0L, -1_000_000_001L))
    }

    @Test
    fun longMinValueDoesNotOverflowIntoAPass() {
        assertEquals(Verdict.DOES_NOT_WORK, ClockVerdict.evaluate(Long.MIN_VALUE, 0L))
        assertEquals(Verdict.DOES_NOT_WORK, ClockVerdict.evaluate(0L, Long.MIN_VALUE))
    }
}

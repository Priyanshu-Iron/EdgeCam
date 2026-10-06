package com.edgecam.core.verdicts

import com.edgecam.core.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals

class BurstRateVerdictTest {
    private fun regular(count: Int, intervalNs: Long): List<Long> = List(count) { it * intervalNs }

    private val working = BurstRateOutcome(30.0, 0, Verdict.WORKS)
    private val inconclusive = BurstRateOutcome(0.0, 0, Verdict.INCONCLUSIVE)
    private val failing = BurstRateOutcome(10.0, 3, Verdict.DOES_NOT_WORK)

    @Test
    fun steady30fpsWorks() {
        val r = BurstRateVerdict.evaluate(regular(30, 33_333_333L), 30)
        assertEquals(30.0, r.fps, 0.01)
        assertEquals(0, r.dropped)
        assertEquals(Verdict.WORKS, r.verdict)
    }

    @Test
    fun missingFrameCountsLongIntervalAndMissingFrame() {
        val ts = regular(30, 33_333_333L).toMutableList()
        ts.removeAt(9)
        val r = BurstRateVerdict.evaluate(ts, 30)
        assertEquals(2, r.dropped)
        assertEquals(Verdict.DOES_NOT_WORK, r.verdict)
    }

    @Test
    fun slowRateDoesNotWork() {
        val r = BurstRateVerdict.evaluate(regular(30, 40_000_000L), 30)
        assertEquals(25.0, r.fps, 0.01)
        assertEquals(Verdict.DOES_NOT_WORK, r.verdict)
    }

    @Test
    fun fewerThanTwoTimestampsIsInconclusive() {
        assertEquals(inconclusive, BurstRateVerdict.evaluate(listOf(5L), 30))
        assertEquals(inconclusive, BurstRateVerdict.evaluate(emptyList(), 30))
    }

    @Test
    fun unsortedTimestampsAreSortedFirst() {
        val r = BurstRateVerdict.evaluate(regular(30, 33_333_333L).reversed(), 30)
        assertEquals(30.0, r.fps, 0.01)
        assertEquals(0, r.dropped)
        assertEquals(Verdict.WORKS, r.verdict)
    }

    @Test
    fun duplicateTimestampsGiveNonPositiveMedianAndAreInconclusive() {
        assertEquals(inconclusive, BurstRateVerdict.evaluate(listOf(100L, 100L, 100L, 100L), 4))
    }

    @Test
    fun evenIntervalCountUsesLowerMiddle() {
        // Intervals 10, 10, 20, 20 ms: lower middle is 10 ms (100 fps); both 20 ms intervals exceed 15 ms.
        val ts = listOf(0L, 10_000_000L, 20_000_000L, 40_000_000L, 60_000_000L)
        val r = BurstRateVerdict.evaluate(ts, 5)
        assertEquals(100.0, r.fps, 0.01)
        assertEquals(2, r.dropped)
    }

    @Test
    fun extraFramesDoNotReduceDropped() {
        assertEquals(0, BurstRateVerdict.evaluate(regular(30, 33_333_333L), 20).dropped)
    }

    @Test
    fun defaultFormatChoosesRaw16ThenRaw10ThenRaw16() {
        assertEquals("RAW16", BurstRateVerdict.defaultFormat(working, failing))
        assertEquals("RAW16", BurstRateVerdict.defaultFormat(working, working))
        assertEquals("RAW10", BurstRateVerdict.defaultFormat(failing, working))
        assertEquals("RAW16", BurstRateVerdict.defaultFormat(failing, failing))
        assertEquals("RAW16", BurstRateVerdict.defaultFormat(inconclusive, inconclusive))
    }
}

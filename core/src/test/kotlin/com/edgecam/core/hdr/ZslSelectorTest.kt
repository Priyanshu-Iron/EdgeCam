package com.edgecam.core.hdr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ZslSelectorTest {
    private val step = 33_333_333L
    private fun t(i: Int) = i * step
    private fun ring(
        exposure: (Int) -> Long = { 5_000_000L },
        complete: (Int) -> Boolean = { true },
        n: Int = 10,
    ) = (0 until n).map { RingEntry(t(it), exposure(it), 100, complete(it)) }

    private val shutter = t(9) + 10_000_000

    @Test
    fun eightNewestMatching() {
        val r = ZslSelector.select(ring(), shutter, 8) as Selection.Ready
        assertEquals((2..9).map { t(it) }, r.timestampsNs)
    }

    @Test
    fun matchesTheNewestExposureOnly() {
        val r = ZslSelector.select(ring({ if (it >= 6) 10_000_000L else 5_000_000L }), shutter, 8)
        assertEquals(Selection.Ready((6..9).map { t(it) }), r)
    }

    @Test
    fun waitsForMissingFrames() {
        val r = ZslSelector.select(ring({ if (it >= 8) 10_000_000L else 5_000_000L }), shutter, 8)
        assertEquals(Selection.Wait(listOf(t(8), t(9)), 1, 10_000_000L, 100), r)
    }

    @Test
    fun incompleteEntriesAreSkipped() {
        val r = ZslSelector.select(ring(complete = { it != 7 }), shutter, 8)
        assertEquals(Selection.Ready(listOf(1, 2, 3, 4, 5, 6, 8, 9).map { t(it) }), r)
    }

    @Test
    fun entriesAfterTheShutterAreNeverChosen() {
        val entries = ring() + RingEntry(t(9) + 20_000_000, 5_000_000L, 100, true)
        val r = ZslSelector.select(entries, shutter, 8) as Selection.Ready
        assertEquals((2..9).map { t(it) }, r.timestampsNs)
        assertFalse(r.timestampsNs.contains(t(9) + 20_000_000))
    }

    @Test
    fun exposureToleranceIsOnePercent() {
        val base = ring(n = 4)
        val near = base.dropLast(1) + RingEntry(t(3), 5_040_000L, 100, true)
        assertEquals(Selection.Ready(listOf(t(0), t(1), t(2), t(3))), ZslSelector.select(near, t(3), 8))
        // Target is the newest (5.06 ms); the 5 ms entries are 1.2% away.
        val far = base.dropLast(1) + RingEntry(t(3), 5_060_000L, 100, true)
        assertEquals(Selection.Wait(listOf(t(3)), 2, 5_060_000L, 100), ZslSelector.select(far, t(3), 8))
    }

    @Test
    fun isoMustMatch() {
        val e = listOf(RingEntry(t(0), 5_000_000L, 200, true), RingEntry(t(1), 5_000_000L, 100, true))
        assertTrue(ZslSelector.select(e, t(1), 8) is Selection.Wait)
    }

    @Test
    fun emptyRing() = assertEquals(Selection.Empty, ZslSelector.select(emptyList(), shutter, 8))

    @Test
    fun noCompleteEntryBeforeShutterIsEmpty() {
        assertEquals(Selection.Empty, ZslSelector.select(ring(), -1, 8))
        assertEquals(Selection.Empty, ZslSelector.select(ring(complete = { false }), shutter, 8))
    }

    @Test
    fun isoToleranceIsOnePercent() {
        fun e(iso: Int) = listOf(RingEntry(t(0), 5_000_000L, iso, true), RingEntry(t(1), 5_000_000L, 1000, true))
        assertTrue(ZslSelector.select(e(1005), t(1), 8, 2) is Selection.Ready)
        assertTrue(ZslSelector.select(e(1015), t(1), 8, 2) is Selection.Wait)
    }

    @Test
    fun argumentsAreValidated() {
        kotlin.test.assertFailsWith<IllegalArgumentException> { ZslSelector.select(ring(), shutter, 0) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { ZslSelector.select(ring(), shutter, 2, 3) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { ZslSelector.select(ring(), shutter, 8, 0) }
    }
}

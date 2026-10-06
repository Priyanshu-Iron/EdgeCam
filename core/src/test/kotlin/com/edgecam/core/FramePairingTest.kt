package com.edgecam.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class FramePairingTest {
    @Test
    fun pair_marksDroppedFramesAndOrphanResults_andSorts() {
        val out = FramePairing.pair(
            frames = listOf(30L to "f30", 10L to "f10"),
            results = listOf(10L to "r10", 20L to "r20", 30L to "r30"),
        )
        assertEquals(listOf(10L, 20L, 30L), out.map { it.timestampNs })
        assertEquals(listOf(true, false, true), out.map { it.complete })
        assertNull(out[1].frame)
        assertEquals("r20", out[1].result)
    }

    @Test
    fun pair_keepsFirstOfDuplicateTimestamps() {
        val out = FramePairing.pair(listOf(10L to "a", 10L to "b"), listOf(10L to "r"))
        assertEquals(1, out.size)
        assertEquals("a", out[0].frame)
    }

    @Test
    fun pair_frameWithoutResultIsIncomplete() {
        assertFalse(FramePairing.pair(listOf(10L to "f"), emptyList<Pair<Long, String>>()).single().complete)
    }
}

package com.edgecam.camera

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.Test

class RequestGroupsTest {
    @Test
    fun noLimit_submitsTheWholeBurstAtOnce() {
        assertEquals(listOf(0..7), requestGroups(8, null))
    }

    @Test
    fun limitAtOrAboveTheFrameCount_isOneGroup() {
        assertEquals(listOf(0..7), requestGroups(8, 8))
        assertEquals(listOf(0..2), requestGroups(3, 4))
    }

    @Test
    fun limitBelowTheFrameCount_splitsInOrder_lastGroupShorter() {
        assertEquals(listOf(0..2, 3..5, 6..7), requestGroups(8, 3))
        assertEquals((0 until 8).map { it..it }, requestGroups(8, 1))
    }

    @Test
    fun limitBelowOne_isRejected() {
        assertFailsWith<IllegalArgumentException> { requestGroups(8, 0) }
    }
}

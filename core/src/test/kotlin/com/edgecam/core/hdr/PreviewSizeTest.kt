package com.edgecam.core.hdr

import kotlin.test.Test
import kotlin.test.assertEquals

class PreviewSizeTest {
    @Test
    fun largestFourByThreeWithinBounds() {
        val s = listOf(4096 to 3072, 1920 to 1440, 1920 to 1080, 1440 to 1080, 640 to 480)
        assertEquals(1920 to 1440, PreviewSize.choose(s))
    }

    @Test
    fun fallsBackToLargestWithinBounds() {
        assertEquals(1920 to 1080, PreviewSize.choose(listOf(1920 to 1080, 1280 to 720)))
    }

    @Test
    fun fallsBackToSmallestWhenNothingFits() {
        assertEquals(2560 to 1440, PreviewSize.choose(listOf(4096 to 3072, 2560 to 1440)))
    }
}

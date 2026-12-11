package com.edgecam.core.night

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

class MotionThumbnailTest {
    @Test
    fun meansMinusBlack() {
        val b = ByteBuffer.allocate(8 * 8 * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until 8) for (x in 0 until 8) b.putShort((y * 8 + x) * 2, (64 + 4 * y).toShort())
        val t = MotionThumbnail.fromRaw16(b, 8, 8, floatArrayOf(64f, 64f, 64f, 64f), 5L)
        assertEquals(2, t.width); assertEquals(2, t.height); assertEquals(5L, t.timestampNs)
        assertEquals(listOf(6f, 6f, 22f, 22f), t.pixels.toList())
    }

    @Test
    fun oddSizeDropsLeftover() {
        val b = ByteBuffer.allocate(10 * 9 * 2).order(ByteOrder.LITTLE_ENDIAN)
        val t = MotionThumbnail.fromRaw16(b, 10, 9, floatArrayOf(0f, 0f, 0f, 0f), 0L)
        assertEquals(2, t.width); assertEquals(2, t.height)
    }
}

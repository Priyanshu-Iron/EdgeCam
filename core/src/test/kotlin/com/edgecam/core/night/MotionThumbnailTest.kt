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
    fun readsUnsignedSamplesFromIndexZeroAndSkipsLeftoverColumns() {
        val b = ByteBuffer.allocateDirect(10 * 4 * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until 4) for (x in 0 until 10) b.putShort((y * 10 + x) * 2, (if (x < 4) 60_000 else if (x < 8) 100 * y else 9_999).toShort())
        b.position(6)
        val t = MotionThumbnail.fromRaw16(b, 10, 4, floatArrayOf(0f, 0f, 0f, 0f), 0L)
        assertEquals(listOf(60_000f, 150f), t.pixels.toList())
        assertEquals(6, b.position())
    }

    @Test
    fun oddSizeDropsLeftover() {
        val b = ByteBuffer.allocate(10 * 9 * 2).order(ByteOrder.LITTLE_ENDIAN)
        val t = MotionThumbnail.fromRaw16(b, 10, 9, floatArrayOf(0f, 0f, 0f, 0f), 0L)
        assertEquals(2, t.width); assertEquals(2, t.height)
    }
}

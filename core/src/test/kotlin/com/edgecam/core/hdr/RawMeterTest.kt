package com.edgecam.core.hdr

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

class RawMeterTest {
    private fun frame(w: Int, h: Int, value: (Int, Int) -> Int): ByteBuffer {
        val b = ByteBuffer.allocate(w * h * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until h) for (x in 0 until w) b.putShort(((y * w + x) * 2), value(x, y).toShort())
        return b
    }

    private val black = floatArrayOf(64f, 64f, 64f, 64f)

    @Test
    fun uniform() {
        val v = Math.round(64 + 0.25 * 959).toInt()
        val s = RawMeter.stats(frame(64, 48) { _, _ -> v }, 64, 48, black, 1023, step = 2)
        assertEquals(0.25, s.p99Max, 1e-3)
        assertEquals(0.0, s.clippedFraction, 0.0)
        assertEquals(0.25, s.geoMeanMid, 1e-3)
    }

    @Test
    fun halfClipped() {
        val s = RawMeter.stats(frame(64, 48) { x, _ -> if (x < 32) 1023 else 200 }, 64, 48, black, 1023, step = 2)
        assertEquals(0.5, s.clippedFraction, 1.0 / 16)
        assertEquals((1023 - 64) / 959.0, s.p99Max, 1e-3)
    }

    @Test
    fun blackPerPosition() {
        val bl = floatArrayOf(60f, 64f, 64f, 68f)
        val s = RawMeter.stats(frame(64, 48) { x, y -> bl[(y and 1) * 2 + (x and 1)].toInt() }, 64, 48, bl, 1023, step = 2)
        assertEquals(1e-4, s.geoMeanMid, 1e-9)
    }
}

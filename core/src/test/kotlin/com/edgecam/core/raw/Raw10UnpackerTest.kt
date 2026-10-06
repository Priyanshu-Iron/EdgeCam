package com.edgecam.core.raw

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class Raw10UnpackerTest {
    // Row 0: pixels 1023, 0, 513, 2. Row 1: pixels 4, 5, 6, 7. Stride 6 (one padding byte per row).
    private val bytes = byteArrayOf(
        0xFF.toByte(), 0x00, 0x80.toByte(), 0x00, 0b10_01_00_11.toByte(), 0x55,
        0x01, 0x01, 0x01, 0x01, 0b11_10_01_00.toByte(), 0x55,
    )
    private val expected = shortArrayOf(1023, 0, 513, 2, 4, 5, 6, 7)

    @Test
    fun unpack_readsHighAndLowBits_andSkipsStridePadding() {
        val out = ShortBuffer.allocate(8)
        Raw10Unpacker.unpack(ByteBuffer.wrap(bytes), 4, 2, 6, out)
        assertContentEquals(expected, out.array())
    }

    @Test
    fun unpack_directBuffers_giveSameValues_andLeavePositionsUntouched() {
        val packed = ByteBuffer.allocateDirect(bytes.size)
        packed.put(bytes).flip()
        val out = ByteBuffer.allocateDirect(8 * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        Raw10Unpacker.unpack(packed, 4, 2, 6, out)
        assertContentEquals(expected, ShortArray(8) { out.get(it) })
        assertEquals(0, packed.position())
        assertEquals(bytes.size, packed.limit())
        assertEquals(0, out.position())
    }

    @Test
    fun unpack_respectsNonZeroPositions() {
        val packed = ByteBuffer.allocate(bytes.size + 3)
        packed.position(3)
        packed.put(bytes)
        packed.position(3)
        val out = ShortBuffer.allocate(10)
        out.position(2)
        Raw10Unpacker.unpack(packed, 4, 2, 6, out)
        assertContentEquals(expected, out.array().copyOfRange(2, 10))
        assertEquals(3, packed.position())
        assertEquals(2, out.position())
    }

    @Test
    fun unpack_rejectsWidthNotMultipleOfFour() {
        assertFailsWith<IllegalArgumentException> {
            Raw10Unpacker.unpack(ByteBuffer.allocate(64), 6, 2, 8, ShortBuffer.allocate(12))
        }
    }

    @Test
    fun unpack_rejectsStrideSmallerThanPackedRow() {
        assertFailsWith<IllegalArgumentException> {
            Raw10Unpacker.unpack(ByteBuffer.allocate(64), 8, 2, 9, ShortBuffer.allocate(16))
        }
    }

    @Test
    fun unpack_rejectsTooFewPackedBytes() {
        // Needs 6 * 1 + 5 = 11 bytes.
        assertFailsWith<IllegalArgumentException> {
            Raw10Unpacker.unpack(ByteBuffer.allocate(10), 4, 2, 6, ShortBuffer.allocate(8))
        }
    }

    @Test
    fun unpack_rejectsTooSmallOutput() {
        assertFailsWith<IllegalArgumentException> {
            Raw10Unpacker.unpack(ByteBuffer.wrap(bytes), 4, 2, 6, ShortBuffer.allocate(7))
        }
    }
}

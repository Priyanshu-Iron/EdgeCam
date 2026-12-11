package com.edgecam.core.jpeg

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UltraHdrInspectorTest {
    private fun soiAt(b: ByteArray, off: Long) {
        assertEquals(0xFF.toByte(), b[off.toInt()]); assertEquals(0xD8.toByte(), b[off.toInt() + 1])
    }

    private val fields = ExifFields("M", "N", "EdgeCam", LocalDateTime.of(2026, 1, 2, 3, 4, 5), 1_000_000, 100, null, null)

    @Test fun plainJpeg() {
        val i = UltraHdrInspector.inspect(JpegFixtures.plain())
        assertTrue(i.isJpeg); assertFalse(i.hasExif); assertEquals(0, i.mpfImages)
        assertNull(i.secondaryImageOffset); assertFalse(i.isUltraHdr)
    }

    @Test fun notJpeg() {
        assertFalse(UltraHdrInspector.inspect(byteArrayOf(1, 2, 3)).isJpeg)
    }

    @Test fun mpfWithXmp() {
        val b = JpegFixtures.withMpf()
        val i = UltraHdrInspector.inspect(b)
        assertEquals(2, i.mpfImages); assertTrue(i.hasHdrgmXmp); assertFalse(i.hasIso21496); assertTrue(i.isUltraHdr)
        soiAt(b, assertNotNull(i.secondaryImageOffset))
    }

    @Test fun mpfWithIso() {
        val b = JpegFixtures.withIso()
        val i = UltraHdrInspector.inspect(b)
        assertTrue(i.hasIso21496); assertFalse(i.hasHdrgmXmp); assertTrue(i.isUltraHdr)
        soiAt(b, assertNotNull(i.secondaryImageOffset))
    }

    @Test fun mpfWithoutMetadataIsNotUltraHdr() {
        val b = JpegFixtures.withMpf()
        val i = UltraHdrInspector.inspect(b).copy(hasHdrgmXmp = false)
        assertFalse(i.isUltraHdr)
    }

    @Test fun survivesExifInsertion() {
        for (src in listOf(JpegFixtures.withMpf(), JpegFixtures.withIso())) {
            val before = assertNotNull(UltraHdrInspector.inspect(src).secondaryImageOffset)
            val out = ExifSplicer.insert(src, fields)
            val i = UltraHdrInspector.inspect(out)
            assertTrue(i.isUltraHdr); assertTrue(i.hasExif); assertEquals(2, i.mpfImages)
            val after = assertNotNull(i.secondaryImageOffset)
            assertEquals((out.size - src.size).toLong(), after - before)
            soiAt(out, after)
        }
    }

    @Test fun truncatedInputDoesNotThrow() {
        val b = JpegFixtures.withMpf()
        for (n in listOf(2, 3, 10, 40, 80, 120)) UltraHdrInspector.inspect(b.copyOf(n))
    }

    @Test fun littleEndianMpf() {
        val b = JpegFixtures.withMpf(littleEndian = true)
        val i = UltraHdrInspector.inspect(b)
        assertTrue(i.isUltraHdr); soiAt(b, assertNotNull(i.secondaryImageOffset))
        val out = ExifSplicer.insert(b, fields)
        assertEquals(primarySize(out), mpfEntry0Size(out, little = true))
    }

    @Test fun hugeMpCountRejected() {
        val i = UltraHdrInspector.inspect(JpegFixtures.withMpf(count = 1_000_000))
        assertFalse(i.isUltraHdr); assertEquals(0, i.mpfImages); assertNull(i.secondaryImageOffset)
    }

    @Test fun offsetPastEndRejected() {
        val i = UltraHdrInspector.inspect(JpegFixtures.withMpf(offsetDelta = 100_000))
        assertFalse(i.isUltraHdr); assertNull(i.secondaryImageOffset)
        assertFalse(UltraHdrInspector.inspect(JpegFixtures.withMpf(offsetDelta = 3)).isUltraHdr) // not at FF D8
    }

    @Test fun corruptSegmentLengthDoesNotThrow() {
        val b = JpegFixtures.withMpf()
        for (pos in listOf(4, 5)) for (v in listOf(0, 1, 0xFF)) {
            val c = b.copyOf(); c[pos] = v.toByte(); UltraHdrInspector.inspect(c)
        }
        // XMP segment length set far past the end: walk stops, file is not Ultra HDR.
        val c = b.copyOf(); c[4] = 0xFF.toByte(); c[5] = 0xFF.toByte()
        assertFalse(UltraHdrInspector.inspect(c).isUltraHdr)
    }

    @Test fun spliceUpdatesPrimarySizeInMpfEntry0() {
        for (src in listOf(JpegFixtures.withMpf(), JpegFixtures.withIso())) {
            val out = ExifSplicer.insert(src, fields)
            assertEquals(UltraHdrInspector.inspect(out).secondaryImageOffset, primarySize(out))
            assertEquals(primarySize(out), mpfEntry0Size(out, little = false))
            assertEquals(0L, mpfEntry0Offset(out))
        }
    }

    private fun primarySize(b: ByteArray): Long = UltraHdrInspector.inspect(b).secondaryImageOffset!!

    private fun mpfPos(b: ByteArray): Int {
        var i = 2
        while (true) { if (b[i] == 0xFF.toByte() && b[i + 1] == 0xE2.toByte() && b[i + 4] == 'M'.code.toByte() && b[i + 5] == 'P'.code.toByte()) return i + 8; i++ }
    }
    private fun u32(b: ByteArray, p: Int, little: Boolean): Long {
        var v = 0L
        for (k in 0 until 4) v = (v shl 8) or (b[if (little) p + 3 - k else p + k].toLong() and 0xFF)
        return v
    }
    private fun mpfEntry0Size(b: ByteArray, little: Boolean): Long = u32(b, mpfPos(b) + 50 + 4, little)
    private fun mpfEntry0Offset(b: ByteArray): Long = u32(b, mpfPos(b) + 50 + 8, false)
}

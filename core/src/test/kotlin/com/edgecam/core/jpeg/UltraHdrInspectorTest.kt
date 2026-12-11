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
}

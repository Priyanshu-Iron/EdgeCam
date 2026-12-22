package com.edgecam.core.jpeg

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ExifSplicerTest {
    private fun fields(exposureNs: Long = 5_000_000, iso: Int = 100) = ExifFields(
        "Make", "Model", "EdgeCam 1.0", LocalDateTime.of(2026, 12, 11, 10, 30, 5),
        exposureNs, iso, 1.8, 5.56,
    )

    /** Minimal little-endian TIFF reader: tag -> (type, count, raw 4 value bytes position). */
    private class Tiff(val b: ByteBuffer) {
        fun ifd(offset: Int): Map<Int, Int> { // tag -> entry position
            val n = b.getShort(offset).toInt() and 0xFFFF
            return (0 until n).associate { i -> val p = offset + 2 + i * 12; (b.getShort(p).toInt() and 0xFFFF) to p }
        }
        fun valuePos(entry: Int): Int {
            val type = b.getShort(entry + 2).toInt(); val count = b.getInt(entry + 4)
            val size = when (type) { 1, 2, 7 -> 1; 3 -> 2; 4 -> 4; 5 -> 8; else -> error("type") } * count
            return if (size <= 4) entry + 8 else b.getInt(entry + 8)
        }
        fun ascii(entry: Int): String { val c = b.getInt(entry + 4); val p = valuePos(entry); return String(ByteArray(c - 1) { b.get(p + it) }) }
        fun short(entry: Int) = b.getShort(valuePos(entry)).toInt() and 0xFFFF
        fun rational(entry: Int): Pair<Long, Long> { val p = valuePos(entry); return (b.getInt(p).toLong() and 0xFFFFFFFFL) to (b.getInt(p + 4).toLong() and 0xFFFFFFFFL) }
    }

    private fun parse(out: ByteArray): Pair<Tiff, Map<Int, Int>> {
        val len = ((out[4].toInt() and 0xFF) shl 8) or (out[5].toInt() and 0xFF)
        val tiffBytes = out.copyOfRange(12, 4 + len)
        val tiff = Tiff(ByteBuffer.wrap(tiffBytes).order(ByteOrder.LITTLE_ENDIAN))
        return tiff to tiff.ifd(tiff.b.getInt(4))
    }

    @Test fun insertsAfterSoi() {
        val src = JpegFixtures.plain()
        val out = ExifSplicer.insert(src, fields())
        assertEquals(0xFF.toByte(), out[0]); assertEquals(0xD8.toByte(), out[1])
        assertEquals(0xFF.toByte(), out[2]); assertEquals(0xE1.toByte(), out[3])
        val len = ((out[4].toInt() and 0xFF) shl 8) or (out[5].toInt() and 0xFF)
        assertEquals("Exif\u0000\u0000", String(out, 6, 6, Charsets.ISO_8859_1))
        assertEquals("II*\u0000", String(out, 12, 4, Charsets.ISO_8859_1))
        assertContentEquals(src.copyOfRange(2, src.size), out.copyOfRange(4 + len, out.size))

        val (tiff, ifd0) = parse(out)
        assertEquals(listOf(0x010F, 0x0110, 0x0112, 0x0131, 0x0132, 0x8769), ifd0.keys.toList())
        assertEquals("Make", tiff.ascii(ifd0.getValue(0x010F)))
        assertEquals("Model", tiff.ascii(ifd0.getValue(0x0110)))
        assertEquals(1, tiff.short(ifd0.getValue(0x0112)))
        assertEquals("EdgeCam 1.0", tiff.ascii(ifd0.getValue(0x0131)))
        assertEquals("2026:12:11 10:30:05", tiff.ascii(ifd0.getValue(0x0132)))
        val exif = tiff.ifd(tiff.b.getInt(ifd0.getValue(0x8769) + 8))
        assertEquals(listOf(0x829A, 0x829D, 0x8827, 0x9000, 0x9003, 0x920A), exif.keys.toList())
        assertEquals(1L to 200L, tiff.rational(exif.getValue(0x829A)))
        assertEquals(180L to 100L, tiff.rational(exif.getValue(0x829D)))
        assertEquals(100, tiff.short(exif.getValue(0x8827)))
        assertEquals(556L to 100L, tiff.rational(exif.getValue(0x920A)))
        assertEquals("2026:12:11 10:30:05", tiff.ascii(exif.getValue(0x9003)))
        val ver = tiff.valuePos(exif.getValue(0x9000))
        assertEquals("0232", String(ByteArray(4) { tiff.b.get(ver + it) }))
    }

    @Test fun optionalFieldsOmitted() {
        val out = ExifSplicer.insert(JpegFixtures.plain(), fields().copy(fNumber = null, focalLengthMm = null))
        val (tiff, ifd0) = parse(out)
        val exif = tiff.ifd(tiff.b.getInt(ifd0.getValue(0x8769) + 8))
        assertEquals(listOf(0x829A, 0x8827, 0x9000, 0x9003), exif.keys.toList())
    }

    private fun exposure(ns: Long): Pair<Long, Long> {
        val (tiff, ifd0) = parse(ExifSplicer.insert(JpegFixtures.plain(), fields(exposureNs = ns)))
        return tiff.rational(tiff.ifd(tiff.b.getInt(ifd0.getValue(0x8769) + 8)).getValue(0x829A))
    }

    @Test fun exposureRational() {
        assertEquals(17L to 1000L, exposure(17_000_000))
        assertEquals(2L to 1L, exposure(2_000_000_000))
    }

    @Test fun isoClamped() {
        val (tiff, ifd0) = parse(ExifSplicer.insert(JpegFixtures.plain(), fields(iso = 102_400)))
        val exif = tiff.ifd(tiff.b.getInt(ifd0.getValue(0x8769) + 8))
        assertEquals(65535, tiff.short(exif.getValue(0x8827)))
    }

    @Test fun replacesTheEncodersExif() {
        val src = JpegFixtures.plain()
        val stub = "Exif\u0000\u0000MM\u0000*".toByteArray(Charsets.ISO_8859_1)
        val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0, (stub.size + 2).toByte()) + stub
        val app0 = byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0, 4, 1, 2)
        val soi = src.copyOf(2); val rest = src.copyOfRange(2, src.size)
        // As Android writes it: APP0, then its own Exif.
        assertContentEquals(ExifSplicer.insert(soi + app0 + rest, fields()), ExifSplicer.insert(soi + app0 + app1 + rest, fields()))
        val once = ExifSplicer.insert(src, fields())
        assertContentEquals(once, ExifSplicer.insert(once, fields()))
        // Replacing a longer block shrinks the primary image; the MPF size entry must follow.
        val uhdr = ExifSplicer.insert(JpegFixtures.withMpf(), fields())
        val long = ExifSplicer.insert(JpegFixtures.withMpf(), fields().copy(software = "EdgeCam with a much longer name"))
        assertContentEquals(uhdr, ExifSplicer.insert(long, fields()))
    }

    @Test fun refusesNonJpeg() {
        assertFailsWith<IllegalArgumentException> { ExifSplicer.insert(byteArrayOf(1, 2, 3, 4), fields()) }
        assertFailsWith<IllegalArgumentException> { ExifSplicer.insert(ByteArray(0), fields()) }
    }

    @Test fun rationalsFitUint32() {
        val (tiff, ifd0) = parse(ExifSplicer.insert(JpegFixtures.plain(), fields(exposureNs = 9_000_000_007L)))
        val (n, d) = tiff.rational(tiff.ifd(tiff.b.getInt(ifd0.getValue(0x8769) + 8)).getValue(0x829A))
        assertEquals(true, n in 1..0xFFFFFFFFL && d in 1..0xFFFFFFFFL)
        assertFailsWith<IllegalArgumentException> { ExifSplicer.insert(JpegFixtures.plain(), fields(exposureNs = -1)) }
    }
}

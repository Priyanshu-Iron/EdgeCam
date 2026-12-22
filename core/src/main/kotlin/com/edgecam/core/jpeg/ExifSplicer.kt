package com.edgecam.core.jpeg

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

data class ExifFields(
    val make: String, val model: String, val software: String, val dateTime: LocalDateTime,
    val exposureNs: Long, val iso: Int, val fNumber: Double?, val focalLengthMm: Double?,
)

object ExifSplicer {
    private val EXIF_ID = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
    private val MPF_ID = "MPF\u0000".toByteArray(Charsets.ISO_8859_1)
    private val DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")

    /**
     * Inserts APP1 "Exif\0\0" + little-endian TIFF right after SOI, replacing an Exif segment the encoder wrote
     * (Android's Ultra HDR encoder adds one that holds only a version). MPF offsets count from the MP header, so they
     * stay valid as long as every change is before it; an Exif segment after it is refused.
     */
    fun insert(jpeg: ByteArray, fields: ExifFields): ByteArray {
        require(JpegWalker.isJpeg(jpeg)) { "not a JPEG (no SOI)" }
        val segments = JpegWalker.segments(jpeg)
        fun JpegSegment.has(marker: Int, id: ByteArray) =
            this.marker == marker && JpegWalker.startsWith(jpeg, payloadStart, payloadEnd, id)
        val replaced = segments.filter { it.has(0xE1, EXIF_ID) }
        val mpfStart = segments.firstOrNull { it.has(0xE2, MPF_ID) }?.payloadStart ?: Int.MAX_VALUE
        require(replaced.all { it.payloadStart < mpfStart }) { "Exif segment after the MPF segment" }
        val tiff = buildTiff(fields)
        val length = 2 + EXIF_ID.size + tiff.size
        require(length <= 0xFFFF) { "EXIF block too large" }
        val out = ByteArrayOutputStream(jpeg.size + length + 2)
        out.write(jpeg, 0, 2)
        out.write(0xFF); out.write(0xE1); out.write(length shr 8); out.write(length and 0xFF)
        out.write(EXIF_ID); out.write(tiff)
        var from = 2
        for (s in replaced) {
            val start = s.payloadStart - 4 // marker and length
            out.write(jpeg, from, start - from)
            from = s.payloadEnd
        }
        out.write(jpeg, from, jpeg.size - from)
        val result = out.toByteArray()
        val growth = result.size - jpeg.size
        // The primary image changed size: patch MP Entry 0's size (offset stays 0).
        for (s in JpegWalker.segments(result)) {
            if (s.marker == 0xE2 && JpegWalker.startsWith(result, s.payloadStart, s.payloadEnd, MPF_ID)) {
                val mpf = UltraHdrInspector.parseMpf(result, s.payloadStart + MPF_ID.size, s.payloadEnd) ?: break
                val buf = ByteBuffer.wrap(result).order(mpf.order)
                val p = mpf.entriesAbs + 4
                val old = buf.getInt(p).toLong() and 0xFFFFFFFFL
                require(old + growth in 0..0xFFFFFFFFL) { "primary image too large" }
                buf.putInt(p, (old + growth).toInt())
                break
            }
        }
        return result
    }

    private class Entry(val tag: Int, val type: Int, val count: Int, val data: ByteArray, val pointer: Boolean = false)

    private fun ascii(tag: Int, s: String): Entry {
        val d = s.toByteArray(Charsets.US_ASCII) + 0
        return Entry(tag, 2, d.size, d)
    }
    private fun short(tag: Int, v: Int) = Entry(tag, 3, 1, le(2) { putShort(v.toShort()) })
    /** Rational with both terms in uint32: reduced exactly only when needed, or scaled down together when they cannot fit. */
    private fun rational(tag: Int, n0: Long, d0: Long): Entry {
        require(n0 >= 0 && d0 > 0) { "invalid rational" }
        var n = n0; var d = d0
        if (n > 0xFFFFFFFFL || d > 0xFFFFFFFFL) { val g = gcd(n, d); n /= g; d /= g }
        while (n > 0xFFFFFFFFL || d > 0xFFFFFFFFL) { n = n shr 1; d = maxOf(d shr 1, 1) }
        return Entry(tag, 5, 1, le(8) { putInt(n.toInt()); putInt(d.toInt()) })
    }
    private fun le(size: Int, f: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).also(f).array()

    private fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)

    /** Serialises one IFD at [offset]; values over 4 bytes follow the entry table. [pointerValue] fills pointer entries. */
    private fun writeIfd(entries: List<Entry>, offset: Int, pointerValue: Int): ByteArray {
        val sorted = entries.sortedBy { it.tag }
        val tableSize = 2 + sorted.size * 12 + 4
        val buf = ByteBuffer.allocate(tableSize + sorted.sumOf { if (it.data.size > 4) (it.data.size + 1) and -2 else 0 })
            .order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(sorted.size.toShort())
        var dataPos = offset + tableSize
        val tail = ByteArrayOutputStream()
        for (e in sorted) {
            buf.putShort(e.tag.toShort()); buf.putShort(e.type.toShort()); buf.putInt(e.count)
            when {
                e.pointer -> buf.putInt(pointerValue)
                e.data.size <= 4 -> { buf.put(e.data); repeat(4 - e.data.size) { buf.put(0) } }
                else -> {
                    buf.putInt(dataPos)
                    tail.write(e.data)
                    if (e.data.size % 2 == 1) tail.write(0)
                    dataPos += (e.data.size + 1) and -2
                }
            }
        }
        buf.putInt(0)
        buf.put(tail.toByteArray())
        return buf.array()
    }

    private fun buildTiff(f: ExifFields): ByteArray {
        val date = f.dateTime.format(DATE_FORMAT)
        require(f.exposureNs >= 0) { "negative exposure" }
        val g = gcd(f.exposureNs, 1_000_000_000L).coerceAtLeast(1)
        val exif = buildList {
            add(rational(0x829A, f.exposureNs / g, 1_000_000_000L / g))
            f.fNumber?.let { add(rational(0x829D, Math.round(it * 100), 100)) }
            add(short(0x8827, minOf(f.iso, 65535).coerceAtLeast(0)))
            add(Entry(0x9000, 7, 4, "0232".toByteArray(Charsets.US_ASCII)))
            add(ascii(0x9003, date))
            f.focalLengthMm?.let { add(rational(0x920A, Math.round(it * 100), 100)) }
        }
        val ifd0 = listOf(
            ascii(0x010F, f.make), ascii(0x0110, f.model), short(0x0112, 1),
            ascii(0x0131, f.software), ascii(0x0132, date),
            Entry(0x8769, 4, 1, ByteArray(4), pointer = true),
        )
        val ifd0Bytes = writeIfd(ifd0, 8, 0)
        val exifOffset = 8 + ifd0Bytes.size
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 0x2A, 0))
        out.write(le(4) { putInt(8) })
        out.write(writeIfd(ifd0, 8, exifOffset))
        out.write(writeIfd(exif, exifOffset, 0))
        return out.toByteArray()
    }
}

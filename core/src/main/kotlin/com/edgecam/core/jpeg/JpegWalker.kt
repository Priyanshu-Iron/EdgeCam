package com.edgecam.core.jpeg

/** One marker segment of the primary image: [marker] byte, payload range excluding the 2 length bytes. */
internal class JpegSegment(val marker: Int, val payloadStart: Int, val payloadEnd: Int)

internal object JpegWalker {
    fun isJpeg(b: ByteArray) = b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()

    /** Segments after SOI up to (excluding) SOS, EOI or the first malformed marker. */
    fun segments(b: ByteArray): List<JpegSegment> {
        val out = ArrayList<JpegSegment>()
        var p = 2
        while (p + 4 <= b.size) {
            if (b[p] != 0xFF.toByte()) break
            val m = b[p + 1].toInt() and 0xFF
            if (m == 0xFF) { p++; continue }                       // fill byte
            if (m == 0xDA || m == 0xD9) break                      // SOS / EOI
            if (m == 0x01 || m in 0xD0..0xD7) { p += 2; continue } // standalone markers
            val len = ((b[p + 2].toInt() and 0xFF) shl 8) or (b[p + 3].toInt() and 0xFF)
            if (len < 2 || p + 2 + len > b.size) break
            out.add(JpegSegment(m, p + 4, p + 2 + len))
            p += 2 + len
        }
        return out
    }

    fun startsWith(b: ByteArray, at: Int, end: Int, prefix: ByteArray): Boolean {
        if (end - at < prefix.size) return false
        for (i in prefix.indices) if (b[at + i] != prefix[i]) return false
        return true
    }
}

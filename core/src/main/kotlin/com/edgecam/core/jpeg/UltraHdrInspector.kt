package com.edgecam.core.jpeg

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class UltraHdrInfo(
    val isJpeg: Boolean, val hasExif: Boolean, val mpfImages: Int, val secondaryImageOffset: Long?,
    val hasHdrgmXmp: Boolean, val hasIso21496: Boolean,
) {
    val isUltraHdr: Boolean get() = mpfImages >= 2 && (hasHdrgmXmp || hasIso21496)
}

object UltraHdrInspector {
    private val EXIF_ID = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
    private val MPF_ID = "MPF\u0000".toByteArray(Charsets.ISO_8859_1)
    private val XMP_ID = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.ISO_8859_1)
    private val HDRGM = "hdrgm:Version".toByteArray(Charsets.ISO_8859_1)
    private val ISO_URN = "urn:iso:std:iso:ts:21496:-1".toByteArray(Charsets.ISO_8859_1)

    /**
     * Walks the markers of the primary image (until SOS) and parses the MPF index (CIPA DC-007). MPF offsets count
     * from the MP header's byte-order mark, so the second image's absolute position is that mark's position plus the offset.
     */
    fun inspect(jpeg: ByteArray): UltraHdrInfo {
        if (!JpegWalker.isJpeg(jpeg)) return UltraHdrInfo(false, false, 0, null, false, false)
        var exif = false; var images = 0; var secondary: Long? = null; var xmp = false; var iso = false
        for (s in JpegWalker.segments(jpeg)) {
            val a = s.payloadStart; val e = s.payloadEnd
            when (s.marker) {
                0xE1 -> {
                    if (JpegWalker.startsWith(jpeg, a, e, EXIF_ID)) exif = true
                    else if (JpegWalker.startsWith(jpeg, a, e, XMP_ID) && contains(jpeg, a + XMP_ID.size, e, HDRGM)) xmp = true
                }
                0xE2 -> {
                    if (JpegWalker.startsWith(jpeg, a, e, ISO_URN)) iso = true
                    else if (JpegWalker.startsWith(jpeg, a, e, MPF_ID) && images == 0) {
                        parseMpf(jpeg, a + MPF_ID.size, e)?.let { images = it.first; secondary = it.second }
                    }
                }
            }
        }
        return UltraHdrInfo(true, exif, images, secondary, xmp, iso)
    }

    /** Returns (image count, absolute offset of the second image or null). */
    private fun parseMpf(b: ByteArray, start: Int, end: Int): Pair<Int, Long?>? {
        if (end - start < 8) return null
        val order = when {
            b[start] == 0x4D.toByte() && b[start + 1] == 0x4D.toByte() -> ByteOrder.BIG_ENDIAN
            b[start] == 0x49.toByte() && b[start + 1] == 0x49.toByte() -> ByteOrder.LITTLE_ENDIAN
            else -> return null
        }
        val buf = ByteBuffer.wrap(b, start, end - start).order(order)
        fun u16(p: Int) = buf.getShort(p).toInt() and 0xFFFF
        fun u32(p: Int) = buf.getInt(p).toLong() and 0xFFFFFFFFL
        fun ok(rel: Long, n: Int) = rel >= 0 && start + rel + n <= end
        if (u16(start + 2) != 0x2A) return null
        val ifd = u32(start + 4)
        if (!ok(ifd, 2)) return null
        val count = u16(start + ifd.toInt())
        if (!ok(ifd + 2, count * 12)) return null
        var images = 0; var entriesRel = -1L; var entriesLen = 0L
        for (i in 0 until count) {
            val p = start + ifd.toInt() + 2 + i * 12
            when (u16(p)) {
                0xB001 -> images = u32(p + 8).toInt()
                0xB002 -> { entriesLen = u32(p + 4); entriesRel = u32(p + 8) }
            }
        }
        var secondary: Long? = null
        if (images >= 2 && entriesLen >= 32 && ok(entriesRel, 32)) {
            val rel = u32(start + entriesRel.toInt() + 16 + 8)
            if (rel > 0) secondary = start + rel
        }
        return images to secondary
    }

    private fun contains(b: ByteArray, from: Int, to: Int, needle: ByteArray): Boolean {
        outer@ for (i in from..to - needle.size) {
            for (j in needle.indices) if (b[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }
}

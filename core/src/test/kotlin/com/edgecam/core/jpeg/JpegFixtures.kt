package com.edgecam.core.jpeg

import java.io.ByteArrayOutputStream

/** Byte-level builders for minimal JPEG files used by the splicer and inspector tests. */
object JpegFixtures {
    const val HDRGM_XMP = "http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta><rdf:Description hdrgm:Version=\"1.0\"/></x:xmpmeta>"
    const val ISO_URN = "urn:iso:std:iso:ts:21496:-1\u0000\u0001\u0002\u0003"

    private val SOI = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
    private val EOI = byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    private val SOS_STUB = byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 4, 0, 0, 0x12, 0x34, 0x56)

    fun segment(marker: Int, payload: ByteArray): ByteArray {
        val len = payload.size + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + payload
    }

    private fun jfif() = segment(0xE0, "JFIF\u0000".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(1, 1, 0, 0, 1, 0, 1, 0, 0))

    fun plain(): ByteArray = SOI + jfif() + SOS_STUB + EOI

    private fun secondary(): ByteArray = SOI + SOS_STUB + EOI

    private var little = false
    private fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()).let { if (little) it.reversedArray() else it }
    private fun be16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte()).let { if (little) it.reversedArray() else it }

    /** APP2 MPF segment (big-endian MP header). [secondaryOffset] is relative to the MP header. */
    private var mpCount = 2
    private var offsetDelta = 0
    private fun mpfSegment(secondaryOffset: Int, secondarySize: Int, primarySize: Int): ByteArray {
        val o = ByteArrayOutputStream()
        o.write("MPF\u0000".toByteArray(Charsets.ISO_8859_1))
        o.write(if (little) byteArrayOf(0x49, 0x49, 0x2A, 0) else byteArrayOf(0x4D, 0x4D, 0, 0x2A)); o.write(be32(8))           // MP header: "MM\0*", first IFD at 8
        o.write(be16(3))
        o.write(be16(0xB000)); o.write(be16(7)); o.write(be32(4)); o.write("0100".toByteArray())
        o.write(be16(0xB001)); o.write(be16(4)); o.write(be32(1)); o.write(be32(mpCount))
        o.write(be16(0xB002)); o.write(be16(7)); o.write(be32(32)); o.write(be32(8 + 2 + 36 + 4))  // entries after IFD + next-IFD
        o.write(be32(0))                                                     // next IFD
        o.write(be32(0x20030000)); o.write(be32(primarySize)); o.write(be32(0)); o.write(be16(0)); o.write(be16(0))
        o.write(be32(0x00000000)); o.write(be32(secondarySize)); o.write(be32(secondaryOffset + offsetDelta)); o.write(be16(0)); o.write(be16(0))
        return segment(0xE2, o.toByteArray())
    }

    private fun multiPicture(vararg metadata: ByteArray): ByteArray {
        val sec = secondary()
        val head = SOI + metadata.fold(ByteArray(0)) { a, b -> a + b }
        // The MPF segment is fixed-size, so its position is known before it is built.
        val mpfLen = mpfSegment(0, 0, 0).size
        val primarySize = head.size + mpfLen + SOS_STUB.size + EOI.size
        val mpfHeaderPos = head.size + 4 /* FF E2 len */ + 4 /* "MPF\0" */
        val secondaryAbs = primarySize
        val mpf = mpfSegment(secondaryAbs - mpfHeaderPos, sec.size, primarySize)
        return head + mpf + SOS_STUB + EOI + sec
    }

    fun withMpf(littleEndian: Boolean = false, count: Int = 2, offsetDelta: Int = 0): ByteArray {
        little = littleEndian; mpCount = count; this.offsetDelta = offsetDelta
        try { return multiPicture(segment(0xE1, HDRGM_XMP.toByteArray(Charsets.ISO_8859_1))) }
        finally { little = false; mpCount = 2; this.offsetDelta = 0 }
    }

    fun withIso(): ByteArray = multiPicture(segment(0xE2, ISO_URN.toByteArray(Charsets.ISO_8859_1)))
}

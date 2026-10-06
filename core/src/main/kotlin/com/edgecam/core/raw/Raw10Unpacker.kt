package com.edgecam.core.raw

import java.nio.ByteBuffer
import java.nio.ShortBuffer

object Raw10Unpacker {
    /**
     * Android RAW10: per 4 pixels, bytes 0..3 hold the high 8 bits; byte 4 holds the low 2 bits,
     * pixel 0 in bits 1:0 up to pixel 3 in bits 7:6. Rows are rowStride bytes apart.
     * Writes width*height samples to out.
     *
     * Uses absolute reads and writes relative to the current positions; neither buffer's
     * position or limit is changed.
     */
    fun unpack(packed: ByteBuffer, width: Int, height: Int, rowStride: Int, out: ShortBuffer) {
        require(width > 0 && width % 4 == 0) { "width must be a positive multiple of 4, was $width" }
        require(height > 0) { "height must be positive, was $height" }
        val packedRowBytes = width / 4 * 5
        require(rowStride >= packedRowBytes) { "rowStride $rowStride is less than $packedRowBytes" }
        val neededBytes = rowStride.toLong() * (height - 1) + packedRowBytes
        require(packed.remaining() >= neededBytes) {
            "packed has ${packed.remaining()} bytes remaining, need $neededBytes"
        }
        val neededSamples = width.toLong() * height
        require(out.remaining() >= neededSamples) {
            "out has ${out.remaining()} samples remaining, need $neededSamples"
        }

        val inBase = packed.position()
        var outIndex = out.position()
        for (row in 0 until height) {
            var inIndex = inBase + row * rowStride
            val rowEnd = inIndex + packedRowBytes
            while (inIndex < rowEnd) {
                val low = packed.get(inIndex + 4).toInt()
                out.put(outIndex, (((packed.get(inIndex).toInt() and 0xFF) shl 2) or (low and 0x3)).toShort())
                out.put(outIndex + 1, (((packed.get(inIndex + 1).toInt() and 0xFF) shl 2) or ((low shr 2) and 0x3)).toShort())
                out.put(outIndex + 2, (((packed.get(inIndex + 2).toInt() and 0xFF) shl 2) or ((low shr 4) and 0x3)).toShort())
                out.put(outIndex + 3, (((packed.get(inIndex + 3).toInt() and 0xFF) shl 2) or ((low shr 6) and 0x3)).toShort())
                inIndex += 5
                outIndex += 4
            }
        }
    }
}

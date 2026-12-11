package com.edgecam.core.night

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Row-major float thumbnail used for motion metering. */
class Thumbnail(val width: Int, val height: Int, val pixels: FloatArray, val timestampNs: Long) {
    override fun equals(other: Any?): Boolean =
        other is Thumbnail && width == other.width && height == other.height && timestampNs == other.timestampNs &&
            pixels.contentEquals(other.pixels)

    override fun hashCode(): Int = ((width * 31 + height) * 31 + timestampNs.hashCode()) * 31 + pixels.contentHashCode()
}

object MotionThumbnail {
    /** 4x4 box mean of a little-endian uint16 raw buffer (from index 0, no row padding), minus the mean black level. */
    fun fromRaw16(buffer: ByteBuffer, width: Int, height: Int, black: FloatArray, timestampNs: Long): Thumbnail {
        val tw = width / 4
        val th = height / 4
        val b = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val blackMean = if (black.isEmpty()) 0f else black.sum() / black.size
        val out = FloatArray(tw * th)
        for (j in 0 until th) {
            for (i in 0 until tw) {
                var sum = 0
                for (dy in 0 until 4) {
                    val rowByte = ((4 * j + dy) * width + 4 * i) * 2
                    for (dx in 0 until 4) sum += b.getShort(rowByte + dx * 2).toInt() and 0xFFFF
                }
                out[j * tw + i] = sum / 16f - blackMean
            }
        }
        return Thumbnail(tw, th, out, timestampNs)
    }
}

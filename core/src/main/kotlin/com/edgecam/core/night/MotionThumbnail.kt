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
        // Whole rows, not single samples: per-sample ByteBuffer reads took over a second per frame in a debug build.
        val samples = buffer.duplicate().apply { clear() }.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val row = ShortArray(width)
        val sums = IntArray(tw)
        val blackMean = if (black.isEmpty()) 0f else black.sum() / black.size
        val out = FloatArray(tw * th)
        for (j in 0 until th) {
            sums.fill(0)
            for (dy in 0 until 4) {
                samples.position((4 * j + dy) * width)
                samples.get(row)
                var x = 0
                for (i in 0 until tw) {
                    sums[i] += (row[x].toInt() and 0xFFFF) + (row[x + 1].toInt() and 0xFFFF) +
                        (row[x + 2].toInt() and 0xFFFF) + (row[x + 3].toInt() and 0xFFFF)
                    x += 4
                }
            }
            for (i in 0 until tw) out[j * tw + i] = sums[i] / 16f - blackMean
        }
        return Thumbnail(tw, th, out, timestampNs)
    }
}

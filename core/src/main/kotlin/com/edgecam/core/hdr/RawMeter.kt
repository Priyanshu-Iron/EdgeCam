package com.edgecam.core.hdr

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

data class MeteringStats(val p99Max: Double, val clippedFraction: Double, val geoMeanMid: Double)

object RawMeter {
    private const val FLOOR = 1e-4

    /** buffer: width*height little-endian uint16 from index 0; black in CFA position order. Quads at (2*step*i, 2*step*j). */
    fun stats(buffer: ByteBuffer, width: Int, height: Int, black: FloatArray, white: Int, step: Int = 8): MeteringStats {
        val b = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val scale = white - black.average().toFloat()
        val stride = 2 * step
        val maxes = ArrayList<Double>()
        var clipped = 0
        var logSum = 0.0
        var y = 0
        while (y + 1 < height) {
            var x = 0
            while (x + 1 < width) {
                var qMax = 0.0
                var sum = 0.0
                for (k in 0 until 4) {
                    val px = x + (k and 1)
                    val py = y + (k shr 1)
                    val raw = b.getShort((py * width + px) * 2).toInt() and 0xFFFF
                    val v = max((raw - black[k]) / scale, 0f).toDouble()
                    qMax = max(qMax, v)
                    sum += v
                }
                maxes.add(qMax)
                if (qMax >= 0.98) clipped++
                logSum += ln(max(sum / 4, FLOOR))
                x += stride
            }
            y += stride
        }
        val n = maxes.size
        if (n == 0) return MeteringStats(0.0, 0.0, FLOOR)
        maxes.sort()
        val rank = min(n, max(1, Math.ceil(0.99 * n).toInt()))
        return MeteringStats(maxes[rank - 1], clipped.toDouble() / n, exp(logSum / n))
    }
}

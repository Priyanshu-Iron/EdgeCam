package com.edgecam.core.stats

import java.math.BigInteger
import kotlin.math.max
import kotlin.math.sqrt

object RawStats {
    /** Top-left of a size x size patch centred in the frame, rounded down to even coordinates. */
    fun centreOrigin(width: Int, height: Int, size: Int): Pair<Int, Int> =
        (((width - size) / 2) and 1.inv()) to (((height - size) / 2) and 1.inv())

    /** Four planes in CFA position order (0,0), (0,1), (1,0), (1,1); position is (row, column) parity. */
    fun patchPlanes(frame: RawFrame, originX: Int, originY: Int, width: Int, height: Int): List<Plane> {
        val pw = width / 2
        val ph = height / 2
        val samples = frame.samples
        return (0 until 4).map { position ->
            val rowParity = position / 2
            val colParity = position % 2
            val values = IntArray(pw * ph)
            for (j in 0 until ph) {
                val rowStart = (originY + 2 * j + rowParity) * frame.width + originX + colParity
                val outStart = j * pw
                for (i in 0 until pw) {
                    values[outStart + i] = samples.get(rowStart + 2 * i).toInt() and 0xFFFF
                }
            }
            Plane(pw, ph, values)
        }
    }

    fun mean(plane: Plane): Double {
        var sum = 0L
        for (v in plane.values) sum += v
        return sum.toDouble() / plane.values.size
    }

    /** Mean over pixels of the unbiased per-pixel variance across frames. Needs at least 2 planes. */
    fun temporalVariance(planes: List<Plane>): Double {
        require(planes.size >= 2) { "temporalVariance needs at least 2 planes" }
        val n = planes.size
        val count = planes[0].values.size
        val arrays = Array(planes.size) { planes[it].values }
        var total = 0.0
        for (i in 0 until count) {
            var sum = 0L
            var sumSq = 0L
            for (a in arrays) {
                val v = a[i].toLong()
                sum += v
                sumSq += v * v
            }
            // n * sumSq - sum^2 is exactly n * (n - 1) * unbiased variance, computed in integers.
            total += (n * sumSq - sum * sum).toDouble() / (n.toDouble() * (n - 1))
        }
        return total / count
    }

    /**
     * [temporalVariance] after removing each frame's mean offset: every pixel of frame k is shifted by
     * (mean of frame k - mean of all frame means), so frame-wide brightness changes (flicker) do not count.
     * Needs at least 2 planes.
     */
    fun temporalVarianceDetrended(planes: List<Plane>): Double {
        require(planes.size >= 2) { "temporalVarianceDetrended needs at least 2 planes" }
        val n = planes.size
        val means = planes.map { mean(it) }
        val average = means.average()
        val shifts = DoubleArray(n) { means[it] - average }
        val arrays = Array(n) { planes[it].values }
        val count = planes[0].values.size
        var total = 0.0
        for (i in 0 until count) {
            var sum = 0.0
            for (k in 0 until n) sum += arrays[k][i] - shifts[k]
            val pixelMean = sum / n
            var squares = 0.0
            for (k in 0 until n) {
                val d = arrays[k][i] - shifts[k] - pixelMean
                squares += d * d
            }
            total += squares / (n - 1)
        }
        return total / count
    }

    /** Pearson correlation of d = a - b with d shifted by (dx, dy). NaN if d has zero variance. */
    fun neighbourCorrelation(a: Plane, b: Plane, dx: Int, dy: Int): Double {
        val w = a.width
        val h = a.height
        var n = 0L
        var sx = 0L
        var sy = 0L
        var sxx = 0L
        var syy = 0L
        var sxy = 0L
        for (y in max(0, -dy) until minOf(h, h - dy)) {
            for (x in max(0, -dx) until minOf(w, w - dx)) {
                val i = y * w + x
                val j = (y + dy) * w + x + dx
                val p = (a.values[i] - b.values[i]).toLong()
                val q = (a.values[j] - b.values[j]).toLong()
                n++
                sx += p
                sy += q
                sxx += p * p
                syy += q * q
                sxy += p * q
            }
        }
        if (n == 0L) return Double.NaN
        val bn = BigInteger.valueOf(n)
        fun big(v: Long) = BigInteger.valueOf(v)
        val varX = bn * big(sxx) - big(sx) * big(sx)
        val varY = bn * big(syy) - big(sy) * big(sy)
        if (varX.signum() == 0 || varY.signum() == 0) return Double.NaN
        val cov = bn * big(sxy) - big(sx) * big(sy)
        return cov.toDouble() / (sqrt(varX.toDouble()) * sqrt(varY.toDouble()))
    }

    /** Share of integer values with no samples between the 1st and 99th percentile (nearest rank, inclusive) of all planes pooled. */
    fun emptyBinShare(planes: List<Plane>): Double {
        var lo = Int.MAX_VALUE
        var hi = Int.MIN_VALUE
        var total = 0L
        for (p in planes) {
            for (v in p.values) {
                if (v < lo) lo = v
                if (v > hi) hi = v
            }
            total += p.values.size
        }
        if (total == 0L) return Double.NaN
        val hist = IntArray(hi - lo + 1)
        for (p in planes) for (v in p.values) hist[v - lo]++
        val rankLow = (total + 99) / 100
        val rankHigh = (99 * total + 99) / 100
        var cumulative = 0L
        var p1 = -1
        var p99 = -1
        for (k in hist.indices) {
            cumulative += hist[k]
            if (p1 < 0 && cumulative >= rankLow) p1 = k
            if (cumulative >= rankHigh) {
                p99 = k
                break
            }
        }
        var empty = 0
        for (k in p1..p99) if (hist[k] == 0) empty++
        return empty.toDouble() / (p99 - p1 + 1)
    }

    /** 1.4826 times the median absolute deviation. */
    fun robustSigma(values: IntArray): Double {
        val median = lowerMedian(values.copyOf())
        val deviations = IntArray(values.size) { kotlin.math.abs(values[it] - median) }
        return 1.4826 * lowerMedian(deviations)
    }

    /** Pixels whose temporal median exceeds the median of all temporal medians by more than sigmas * max(robustSigma, 0.5). */
    fun hotPixelCount(planes: List<Plane>, sigmas: Double = 8.0): Int {
        val count = planes[0].values.size
        val arrays = Array(planes.size) { planes[it].values }
        val scratch = IntArray(arrays.size)
        val medians = IntArray(count)
        for (i in 0 until count) {
            for (k in arrays.indices) scratch[k] = arrays[k][i]
            scratch.sort()
            medians[i] = scratch[(scratch.size - 1) / 2]
        }
        val centre = lowerMedian(medians.copyOf())
        val threshold = centre + sigmas * max(robustSigma(medians), 0.5)
        return medians.count { it > threshold }
    }

    /** Variance in DN^2 predicted by a noise profile (s, o) at signalDn above black, for range = white - black. */
    fun predictedVarianceDn(s: Double, o: Double, signalDn: Double, range: Double): Double =
        (s * (signalDn / range) + o) * range * range

    /** Sorts [a] in place and returns the lower middle element. */
    private fun lowerMedian(a: IntArray): Int {
        a.sort()
        return a[(a.size - 1) / 2]
    }
}

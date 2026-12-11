package com.edgecam.core.night

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sqrt

data class MotionTuning(
    val tile: Int = 32, val levels: Int = 4, val radius: Int = 2, val textureRatio: Double = 2.0,
    val matchSadFactor: Double = 2.5, val minValidFraction: Double = 0.1, val centreSigma: Double = 0.3,
    val subjectPercentile: Double = 0.9, val historySize: Int = 6, val historyWindowNs: Long = 2_000_000_000,
    val historyPercentile: Double = 0.75, val stillSpeedPxPerS: Double = 8.0, val gyroWindowNs: Long = 1_000_000_000,
    val fallbackSpeedPxPerS: Double = 30.0, val minSpeedPxPerS: Double = 1.0,
    /**
     * Floor on the sigma used by the validity gates only (FlowEstimate.noiseSigma stays the measured value). Measured
     * sigma on a clean, smooth thumbnail is ~0.3, which rejects sub-pixel-mismatched and edge-clamped tiles that are
     * in fact well matched; 3.0 was the smallest round value that satisfies the noise-free acceptance tests.
     */
    val sigmaFloor: Double = 3.0,
    /** A tile is valid only if its best L0 distance is at most this fraction of the mean distance over the L0 search window. */
    val distinctRatio: Double = 0.8,
    /** At levels above L0 the distance gains offsetPenalty x gate sigma per pixel of |dx| + |dy|, so periodic textures and noise do not pull the search away from zero. */
    val offsetPenalty: Double = 0.5,
    /** Offset-agreement tolerance (thumbnail px) and the number of valid 8-neighbours that must agree with a tile; both reject isolated false matches. */
    val neighbourTolerance: Double = 1.0,
    val neighbourAgreement: Int = 2,
    /** Fewer tiles than this left after the neighbour filter: no estimate. */
    val minKeptTiles: Int = 3,
)

data class FlowEstimate(
    val subjectSpeedPxPerS: Double, val globalSpeedPxPerS: Double, val validFraction: Double,
    val noiseSigma: Double, val validTiles: Int, val tiles: Int,
)

/**
 * Block-matching flow between two thumbnails. Not thread-safe: one per camera thread. The previous frame's pyramid is
 * cached by thumbnail identity (minValidFraction is tested on the tiles valid before the neighbour filter), so a Thumbnail (and its pixel array) must not be mutated or reused once passed to flow.
 */
class MotionMeter(private val tuning: MotionTuning = MotionTuning()) {
    /** One pyramid level; integral is the (w + 1) x (h + 1) summed-area table of px. */
    private class Level(val w: Int, val h: Int, val px: FloatArray, val integral: DoubleArray)

    /** Pyramid of one thumbnail; levels above L0 keep their buffers between fills. */
    private inner class Pyramid {
        var source: Thumbnail? = null
        val levels = ArrayList<Level>()
        private val buffers = arrayOfNulls<FloatArray>(tuning.levels)
        private val integrals = arrayOfNulls<DoubleArray>(tuning.levels)

        private fun integralOf(k: Int, w: Int, h: Int, px: FloatArray): DoubleArray {
            val size = (w + 1) * (h + 1)
            val a = integrals[k]?.takeIf { it.size == size } ?: DoubleArray(size).also { integrals[k] = it }
            val stride = w + 1
            for (y in 0 until h) {
                var row = 0.0
                for (x in 0 until w) {
                    row += px[y * w + x]
                    a[(y + 1) * stride + x + 1] = a[y * stride + x + 1] + row
                }
            }
            return a
        }

        fun fill(t: Thumbnail) {
            source = t
            levels.clear()
            levels.add(Level(t.width, t.height, t.pixels, integralOf(0, t.width, t.height, t.pixels)))
            for (k in 1 until tuning.levels) {
                val l = levels[k - 1]
                if (l.w < 2 || l.h < 2) break
                val w = l.w / 2
                val h = l.h / 2
                val buf = buffers[k]?.takeIf { it.size == w * h } ?: FloatArray(w * h).also { buffers[k] = it }
                downInto(l, buf)
                levels.add(Level(w, h, buf, integralOf(k, w, h, buf)))
            }
            pyramidBuilds++
        }
    }

    private var cached = Pyramid()
    private var spare = Pyramid()

    /** Number of pyramids built so far (a metered frame builds one: the previous frame's is cached). */
    internal var pyramidBuilds = 0
        private set

    fun noiseSigma(t: Thumbnail): Double {
        val w = t.width
        val h = t.height
        if (w < 3 || h < 3) return 0.0
        val p = t.pixels
        var sum = 0.0
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                val r = p[i - w - 1] - 2 * p[i - w] + p[i - w + 1] -
                    2 * p[i - 1] + 4 * p[i] - 2 * p[i + 1] +
                    p[i + w - 1] - 2 * p[i + w] + p[i + w + 1]
                sum += abs(r.toDouble())
            }
        }
        return sqrt(Math.PI / 2) / (6.0 * (w - 2) * (h - 2)) * sum
    }

    private fun downInto(l: Level, o: FloatArray) {
        val w = l.w / 2
        val h = l.h / 2
        for (y in 0 until h) for (x in 0 until w) {
            val i = 2 * y * l.w + 2 * x
            o[y * w + x] = (l.px[i] + l.px[i + 1] + l.px[i + l.w] + l.px[i + l.w + 1]) * 0.25f
        }
    }

    /** Test hook: use the straightforward two-pass distance (the reference the fast path must agree with). */
    internal var referenceDistance = false

    private var diff = FloatArray(0)

    private fun rect(l: Level, x: Int, y: Int, s: Int): Double {
        val st = l.w + 1
        return l.integral[(y + s) * st + x + s] - l.integral[y * st + x + s] - l.integral[(y + s) * st + x] + l.integral[y * st + x]
    }

    /**
     * Mean absolute difference of cur tile at (x0,y0,s) against prev displaced by (dx,dy), after removing the mean
     * difference (robust to the frame-to-frame brightness change that flicker and gain steps cause); samples clamped.
     * Fully interior windows take the mean difference from the summed-area tables and need one pass over the samples.
     */
    private fun sad(cur: Level, prev: Level, x0: Int, y0: Int, s: Int, dx: Int, dy: Int): Double {
        val px0 = x0 + dx
        val py0 = y0 + dy
        val interior = !referenceDistance && x0 >= 0 && y0 >= 0 && x0 + s <= cur.w && y0 + s <= cur.h &&
            px0 >= 0 && py0 >= 0 && px0 + s <= prev.w && py0 + s <= prev.h
        if (interior) {
            val mean = (rect(cur, x0, y0, s) - rect(prev, px0, py0, s)) / (s * s)
            val cp = cur.px
            val pp = prev.px
            var total = 0.0
            for (j in 0 until s) {
                var ci = (y0 + j) * cur.w + x0
                var pi = (py0 + j) * prev.w + px0
                for (i in 0 until s) {
                    total += abs((cp[ci] - pp[pi]) - mean)
                    ci++; pi++
                }
            }
            return total / (s * s)
        }
        return sadClamped(cur, prev, x0, y0, s, dx, dy)
    }

    private fun sadClamped(cur: Level, prev: Level, x0: Int, y0: Int, s: Int, dx: Int, dy: Int): Double {
        if (diff.size < s * s) diff = FloatArray(s * s)
        var sum = 0.0
        val w = cur.w
        val h = cur.h
        var n = 0
        for (j in 0 until s) {
            val y = (y0 + j).coerceIn(0, h - 1)
            val py = (y0 + j + dy).coerceIn(0, prev.h - 1)
            for (i in 0 until s) {
                val x = (x0 + i).coerceIn(0, w - 1)
                val px = (x0 + i + dx).coerceIn(0, prev.w - 1)
                val d = cur.px[y * w + x] - prev.px[py * prev.w + px]
                diff[n++] = d
                sum += d
            }
        }
        val mean = sum / n
        var total = 0.0
        for (k in 0 until n) total += abs(diff[k] - mean)
        return total / n
    }

    private fun gradientEnergy(p: Level, x0: Int, y0: Int, s: Int): Double {
        var sum = 0.0
        for (y in y0 until y0 + s - 1) for (x in x0 until x0 + s - 1) {
            val c = p.px[y * p.w + x]
            val gx = p.px[y * p.w + x + 1] - c
            val gy = p.px[(y + 1) * p.w + x] - c
            sum += gx * gx + gy * gy
        }
        return sum / ((s - 1) * (s - 1))
    }

    fun flow(previous: Thumbnail, current: Thumbnail): FlowEstimate? {
        val dtNs = current.timestampNs - previous.timestampNs
        if (dtNs <= 0 || dtNs > 500_000_000L) return null
        if (previous.width != current.width || previous.height != current.height) return null
        val t = tuning
        val tx = current.width / t.tile
        val ty = current.height / t.tile
        if (tx <= 0 || ty <= 0) return null
        val sigma = noiseSigma(current)
        val gate = maxOf(sigma, t.sigmaFloor)
        // The previous thumbnail is usually the last call's current one: its pyramid is cached, so only one is built.
        val prevP: Pyramid
        val curP: Pyramid
        if (cached.source === previous) { prevP = cached; curP = spare } else { prevP = spare; curP = cached; prevP.fill(previous) }
        curP.fill(current)
        cached = curP
        spare = prevP
        val prevL = prevP.levels
        val curL = curP.levels
        val levels = prevL.size
        val texThresh = t.textureRatio * 4 * gate * gate
        val sadThresh = t.matchSadFactor * gate
        val dtS = dtNs / 1e9
        val n = tx * ty
        val speeds = DoubleArray(n)
        val weights = DoubleArray(n)
        val vx = DoubleArray(n)
        val vy = DoubleArray(n)
        var valid = 0
        for (j in 0 until ty) for (i in 0 until tx) {
            val cx0 = i * t.tile + t.tile / 2.0
            val cy0 = j * t.tile + t.tile / 2.0
            var ox = 0
            var oy = 0
            var bestD = 0.0
            for (l in levels - 1 downTo 0) {
                if (l != levels - 1) { ox *= 2; oy *= 2 }
                val s = maxOf(t.tile shr l, 8)
                val scale = (1 shl l).toDouble()
                val x0 = floor(cx0 / scale - s / 2.0 + 0.5).toInt()
                val y0 = floor(cy0 / scale - s / 2.0 + 0.5).toInt()
                val sx = ox
                val sy = oy
                var bx = sx
                var by = sy
                var bd = Double.MAX_VALUE
                var windowSum = 0.0
                for (dy in sy - t.radius..sy + t.radius) for (dx in sx - t.radius..sx + t.radius) {
                    val raw = sad(curL[l], prevL[l], x0, y0, s, dx, dy)
                    windowSum += raw
                    val d = if (l == 0) raw else raw + t.offsetPenalty * gate * (abs(dx) + abs(dy))
                    val better = d < bd || (d == bd && (
                        abs(dx) + abs(dy) < abs(bx) + abs(by) ||
                            (abs(dx) + abs(dy) == abs(bx) + abs(by) && (dy < by || (dy == by && dx < bx)))))
                    if (better) { bd = d; bx = dx; by = dy }
                }
                ox = bx; oy = by; bestD = bd
                if (l == 0) {
                    val windowMean = windowSum / ((2 * t.radius + 1) * (2 * t.radius + 1))
                    val s0 = bd
                    val fx = subPixel(sad(curL[0], prevL[0], x0, y0, s, bx - 1, by), s0, sad(curL[0], prevL[0], x0, y0, s, bx + 1, by))
                    val fy = subPixel(sad(curL[0], prevL[0], x0, y0, s, bx, by - 1), s0, sad(curL[0], prevL[0], x0, y0, s, bx, by + 1))
                    val idx = j * tx + i
                    val ge = gradientEnergy(prevL[0], i * t.tile, j * t.tile, t.tile)
                    val ok = ge >= texThresh && bestD <= sadThresh && bestD < t.distinctRatio * windowMean &&
                        maxOf(abs(bx - sx), abs(by - sy)) < t.radius
                    if (ok) {
                        valid++
                        vx[idx] = bx + fx; vy[idx] = by + fy
                        speeds[idx] = 4 * hypot(bx + fx, by + fy) / dtS
                        val ux = cx0 / current.width - 0.5
                        val uy = cy0 / current.height - 0.5
                        weights[idx] = exp(-(ux * ux + uy * uy) / (2 * t.centreSigma * t.centreSigma))
                    } else {
                        weights[idx] = -1.0
                    }
                }
            }
        }
        // Spatial consistency: an isolated tile whose offset no neighbour shares is a false match.
        val gated = valid
        val drop = BooleanArray(n)
        for (j in 0 until ty) for (i in 0 until tx) {
            val idx = j * tx + i
            if (weights[idx] < 0) continue
            var agree = 0
            for (nj in maxOf(j - 1, 0)..minOf(j + 1, ty - 1)) for (ni in maxOf(i - 1, 0)..minOf(i + 1, tx - 1)) {
                val o = nj * tx + ni
                if (o != idx && weights[o] >= 0 && hypot(vx[o] - vx[idx], vy[o] - vy[idx]) <= t.neighbourTolerance) agree++
            }
            if (agree < t.neighbourAgreement) drop[idx] = true
        }
        for (idx in 0 until n) if (drop[idx]) { weights[idx] = -1.0; valid-- }
        if (gated.toDouble() / n < t.minValidFraction || valid == 0 || valid < t.minKeptTiles) return null
        val vs = DoubleArray(valid)
        val ws = DoubleArray(valid)
        var k = 0
        for (idx in 0 until n) if (weights[idx] >= 0) { vs[k] = speeds[idx]; ws[k] = weights[idx]; k++ }
        val order = (0 until valid).sortedBy { vs[it] }
        val total = ws.sum()
        fun pct(q: Double): Double {
            var cum = 0.0
            for (o in order) { cum += ws[o]; if (cum >= q * total) return vs[o] }
            return vs[order.last()]
        }
        return FlowEstimate(pct(t.subjectPercentile), pct(0.5), valid.toDouble() / n, sigma, valid, n)
    }

    private fun subPixel(sMinus: Double, s0: Double, sPlus: Double): Double {
        val den = sMinus - 2 * s0 + sPlus
        return if (den > 0) (0.5 * (sMinus - sPlus) / den).coerceIn(-0.5, 0.5) else 0.0
    }
}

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
)

data class FlowEstimate(
    val subjectSpeedPxPerS: Double, val globalSpeedPxPerS: Double, val validFraction: Double,
    val noiseSigma: Double, val validTiles: Int, val tiles: Int,
)

/** Block-matching flow between two thumbnails. Not thread-safe: one per camera thread. */
class MotionMeter(private val tuning: MotionTuning = MotionTuning()) {
    private companion object {
        /**
         * Floor on the sigma used by the validity thresholds only. Measured sigma on a clean, smooth thumbnail is
         * ~0.3, which rejects sub-pixel-mismatched and edge-clamped tiles that are in fact well matched; 3.0 was
         * the smallest round value that satisfies the noise-free integerShift/subPixel acceptance tests.
         */
        const val SIGMA_FLOOR = 3.0
    }
    private class Level(val w: Int, val h: Int, val px: FloatArray)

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

    private fun down(l: Level): Level {
        val w = l.w / 2
        val h = l.h / 2
        val o = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val i = 2 * y * l.w + 2 * x
            o[y * w + x] = (l.px[i] + l.px[i + 1] + l.px[i + l.w] + l.px[i + l.w + 1]) * 0.25f
        }
        return Level(w, h, o)
    }

    /** Mean absolute difference of cur tile at (x0,y0,s) against prev displaced by (dx,dy); samples clamped. */
    private fun sad(cur: Level, prev: Level, x0: Int, y0: Int, s: Int, dx: Int, dy: Int): Double {
        var sum = 0.0
        val w = cur.w
        val h = cur.h
        for (j in 0 until s) {
            val y = (y0 + j).coerceIn(0, h - 1)
            val py = (y0 + j + dy).coerceIn(0, prev.h - 1)
            for (i in 0 until s) {
                val x = (x0 + i).coerceIn(0, w - 1)
                val px = (x0 + i + dx).coerceIn(0, prev.w - 1)
                sum += abs(cur.px[y * w + x] - prev.px[py * prev.w + px])
            }
        }
        return sum / (s * s)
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
        val gate = maxOf(sigma, SIGMA_FLOOR)
        val prevL = ArrayList<Level>()
        val curL = ArrayList<Level>()
        prevL.add(Level(previous.width, previous.height, previous.pixels))
        curL.add(Level(current.width, current.height, current.pixels))
        for (k in 1 until t.levels) {
            if (prevL[k - 1].w < 2 || prevL[k - 1].h < 2) break
            prevL.add(down(prevL[k - 1])); curL.add(down(curL[k - 1]))
        }
        val levels = prevL.size
        val texThresh = t.textureRatio * 4 * gate * gate
        val sadThresh = t.matchSadFactor * gate
        val dtS = dtNs / 1e9
        val n = tx * ty
        val speeds = DoubleArray(n)
        val weights = DoubleArray(n)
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
                for (dy in sy - t.radius..sy + t.radius) for (dx in sx - t.radius..sx + t.radius) {
                    val d = sad(curL[l], prevL[l], x0, y0, s, dx, dy)
                    val better = d < bd || (d == bd && (
                        abs(dx) + abs(dy) < abs(bx) + abs(by) ||
                            (abs(dx) + abs(dy) == abs(bx) + abs(by) && (dy < by || (dy == by && dx < bx)))))
                    if (better) { bd = d; bx = dx; by = dy }
                }
                ox = bx; oy = by; bestD = bd
                if (l == 0) {
                    val s0 = bd
                    val fx = subPixel(sad(curL[0], prevL[0], x0, y0, s, bx - 1, by), s0, sad(curL[0], prevL[0], x0, y0, s, bx + 1, by))
                    val fy = subPixel(sad(curL[0], prevL[0], x0, y0, s, bx, by - 1), s0, sad(curL[0], prevL[0], x0, y0, s, bx, by + 1))
                    val idx = j * tx + i
                    val ge = gradientEnergy(prevL[0], i * t.tile, j * t.tile, t.tile)
                    val ok = ge >= texThresh && bestD <= sadThresh
                    if (ok) {
                        valid++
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
        if (valid.toDouble() / n < t.minValidFraction || valid == 0) return null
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

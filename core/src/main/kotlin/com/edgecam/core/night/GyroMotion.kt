package com.edgecam.core.night

import com.edgecam.core.GyroSample
import kotlin.math.sqrt

object GyroMotion {
    fun focalPx(focalMm: Float, sensorWidthMm: Float, pixelArrayWidth: Int): Double =
        focalMm.toDouble() * pixelArrayWidth / sensorWidthMm.toDouble()

    fun speedPxPerS(samples: List<GyroSample>, fromNs: Long, toNs: Long, focalPx: Double, halfDiagonalPx: Double): Double? {
        var sum = 0.0
        var n = 0
        for (s in samples) {
            if (s.timestampNs < fromNs || s.timestampNs > toNs) continue
            val x = s.x.toDouble()
            val y = s.y.toDouble()
            val v = focalPx * sqrt(x * x + y * y) + 0.5 * halfDiagonalPx * kotlin.math.abs(s.z.toDouble())
            sum += v * v
            n++
        }
        return if (n == 0) null else sqrt(sum / n)
    }
}

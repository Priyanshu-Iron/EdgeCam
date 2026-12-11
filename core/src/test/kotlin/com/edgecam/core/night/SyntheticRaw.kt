package com.edgecam.core.night

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

object SyntheticRaw {
    data class Region(val x0: Int, val y0: Int, val x1: Int, val y1: Int, val rx: Double, val ry: Double)

    val black = floatArrayOf(64f, 64f, 64f, 64f)
    const val DT_NS = 133_333_333L

    private val fx = DoubleArray(24)
    private val fy = DoubleArray(24)
    private val phi = DoubleArray(24)

    init {
        val r = Random(7)
        for (k in 0 until 24) {
            fx[k] = (r.nextDouble() * 2 - 1) / 32.0
            fy[k] = (r.nextDouble() * 2 - 1) / 32.0
            phi[k] = r.nextDouble() * 2 * PI
        }
    }

    private fun scene(x: Double, y: Double): Double {
        var s = 64.0 + 360.0
        for (k in 0 until 24) s += 12 * sin(2 * PI * (fx[k] * x + fy[k] * y) + phi[k])
        return s
    }

    fun frame(width: Int, height: Int, shiftX: Double, shiftY: Double, noiseSigma: Double, seed: Long, region: Region? = null): ByteBuffer {
        val buf = ByteBuffer.allocate(width * height * 2).order(ByteOrder.LITTLE_ENDIAN)
        val rnd = Random(seed)
        for (y in 0 until height) for (x in 0 until width) {
            val inR = region != null && x >= region.x0 && x < region.x1 && y >= region.y0 && y < region.y1
            val sx = if (inR) region!!.rx else shiftX
            val sy = if (inR) region!!.ry else shiftY
            val v = scene(x - sx, y - sy) + noiseSigma * rnd.nextGaussian()
            buf.putShort(((y * width + x) * 2), v.roundToInt().coerceIn(0, 1023).toShort())
        }
        return buf
    }

    fun flat(width: Int, height: Int, value: Int, noiseSigma: Double, seed: Long): ByteBuffer {
        val buf = ByteBuffer.allocate(width * height * 2).order(ByteOrder.LITTLE_ENDIAN)
        val rnd = Random(seed)
        for (i in 0 until width * height) buf.putShort(i * 2, (value + noiseSigma * rnd.nextGaussian()).roundToInt().coerceIn(0, 1023).toShort())
        return buf
    }

    fun thumb(width: Int, height: Int, shiftX: Double, shiftY: Double, noiseSigma: Double, seed: Long, ts: Long, region: Region? = null): Thumbnail =
        MotionThumbnail.fromRaw16(frame(width, height, shiftX, shiftY, noiseSigma, seed, region), width, height, black, ts)
}

package com.edgecam.core.night

import java.util.Random
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MotionMeterTest {
    private val dt = SyntheticRaw.DT_NS
    private val meter = MotionMeter()
    private fun pair(sx: Double, sy: Double, noise: Double, region: SyntheticRaw.Region? = null, s1: Long = 1, s2: Long = 2): Pair<Thumbnail, Thumbnail> {
        val a = SyntheticRaw.thumb(1024, 768, 0.0, 0.0, noise, s1, 0)
        val b = SyntheticRaw.thumb(1024, 768, sx, sy, noise, s2, dt, region)
        return a to b
    }
    private fun near(expected: Double, actual: Double, rel: Double) =
        assertTrue(abs(actual - expected) <= rel * expected, "expected $expected +-${rel * 100}% got $actual")

    @Test
    fun integerShift() {
        val (a, b) = pair(16.0, -8.0, 0.0)
        val f = assertNotNull(meter.flow(a, b))
        near(134.16, f.subjectSpeedPxPerS, 0.05); near(134.16, f.globalSpeedPxPerS, 0.05)
        assertTrue(f.validFraction >= 0.9, "valid ${f.validFraction}")
    }

    @Test
    fun subPixel() {
        val (a, b) = pair(6.0, 0.0, 0.0)
        near(45.0, assertNotNull(meter.flow(a, b)).subjectSpeedPxPerS, 0.10)
    }

    @Test
    fun noisy() {
        val (a, b) = pair(16.0, -8.0, 15.0)
        val f = assertNotNull(meter.flow(a, b))
        near(134.16, f.subjectSpeedPxPerS, 0.10)
        assertTrue(f.validFraction >= 0.8, "valid ${f.validFraction}")
    }

    @Test
    fun static() {
        val (a, b) = pair(0.0, 0.0, 15.0)
        val f = assertNotNull(meter.flow(a, b))
        assertTrue(f.subjectSpeedPxPerS <= 5.0, "subject ${f.subjectSpeedPxPerS}")
    }

    @Test
    fun flatIsInvalid() {
        val a = MotionThumbnail.fromRaw16(SyntheticRaw.flat(1024, 768, 264, 15.0, 1), 1024, 768, SyntheticRaw.black, 0)
        val b = MotionThumbnail.fromRaw16(SyntheticRaw.flat(1024, 768, 264, 15.0, 2), 1024, 768, SyntheticRaw.black, dt)
        assertNull(meter.flow(a, b))
    }

    @Test
    fun movingSubject() {
        val (a, b) = pair(0.0, 0.0, 0.0, SyntheticRaw.Region(384, 256, 640, 512, 40.0, 0.0))
        val f = assertNotNull(meter.flow(a, b))
        assertTrue(f.globalSpeedPxPerS <= 10.0, "global ${f.globalSpeedPxPerS}")
        assertTrue(f.subjectSpeedPxPerS in 240.0..345.0, "subject ${f.subjectSpeedPxPerS}")
    }

    @Test
    fun timestampGap() {
        val a = SyntheticRaw.thumb(1024, 768, 0.0, 0.0, 0.0, 1, 0)
        for (gap in listOf(0L, 600_000_000L)) {
            val b = SyntheticRaw.thumb(1024, 768, 16.0, 0.0, 0.0, 2, gap)
            assertNull(meter.flow(a, b))
        }
    }

    @Test
    fun noiseSigma() {
        val r = Random(3)
        val px = FloatArray(256 * 192) { (100 + 10 * r.nextGaussian()).toFloat() }
        val s = meter.noiseSigma(Thumbnail(256, 192, px, 0))
        assertEquals(10.0, s, 0.5)
    }
}

class MotionMeterTimingTest {
    @Test
    fun bigFrameTiming() {
        val a = SyntheticRaw.frame(4096, 3072, 0.0, 0.0, 5.0, 1)
        val b = SyntheticRaw.frame(4096, 3072, 16.0, -8.0, 5.0, 2)
        val t0 = System.nanoTime()
        val ta = MotionThumbnail.fromRaw16(a, 4096, 3072, SyntheticRaw.black, 0)
        val tb = MotionThumbnail.fromRaw16(b, 4096, 3072, SyntheticRaw.black, SyntheticRaw.DT_NS)
        val f = MotionMeter().flow(ta, tb)
        println("TIMING 4096x3072 fromRaw16 x2 + flow: ${(System.nanoTime() - t0) / 1_000_000} ms, flow=$f")
    }
}

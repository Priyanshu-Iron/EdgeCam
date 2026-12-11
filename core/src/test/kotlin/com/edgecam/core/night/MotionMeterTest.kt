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
    fun reportedSigmaIsMeasuredNotFloored() {
        val (a, b) = pair(16.0, -8.0, 0.0)
        val measured = meter.noiseSigma(b)
        assertTrue(measured < MotionTuning().sigmaFloor, "clean frame sigma $measured should sit below the floor")
        assertEquals(measured, assertNotNull(meter.flow(a, b)).noiseSigma, 0.0)
    }

    @Test
    fun sigmaFloorIsTuning() {
        assertEquals(3.0, MotionTuning().sigmaFloor, 0.0)
        val (a, b) = pair(16.0, -8.0, 0.0)
        assertNull(MotionMeter(MotionTuning(sigmaFloor = 100.0)).flow(a, b))
    }

    @Test
    fun previousPyramidCacheGivesIdenticalResults() {
        val a = SyntheticRaw.thumb(1024, 768, 0.0, 0.0, 5.0, 1, 0)
        val b = SyntheticRaw.thumb(1024, 768, 16.0, -8.0, 5.0, 2, dt)
        val c = SyntheticRaw.thumb(1024, 768, 30.0, -10.0, 5.0, 3, 2 * dt)
        val cached = MotionMeter()
        val ab = cached.flow(a, b)
        val builtAfterFirst = cached.pyramidBuilds
        val bc = cached.flow(b, c)
        assertEquals(2, builtAfterFirst)
        assertEquals(3, cached.pyramidBuilds, "second call must reuse the pyramid of b")
        assertEquals(MotionMeter().flow(a, b), ab)
        assertEquals(MotionMeter().flow(b, c), bc)
        assertNotNull(bc)
        // a non-consecutive call rebuilds and still agrees
        assertEquals(MotionMeter().flow(a, c), cached.flow(a, c))
    }

    /** Fine periodic texture under sensor noise, same pattern in both frames (a static scene). */
    private fun periodicThumb(seed: Long, ts: Long): Thumbnail {
        val w = 512
        val h = 384
        val r = Random(seed)
        val px = FloatArray(w * h) { i ->
            val x = i % w
            val y = i / w
            (60 + 12 * Math.sin(2 * Math.PI * x / 4.0 + 1) * Math.sin(2 * Math.PI * y / 5.2 + 2) + 4 * r.nextGaussian()).toFloat()
        }
        return Thumbnail(w, h, px, ts)
    }

    /** Coarse levels of a periodic texture alias; offsets ran away to +-30 thumbnail px on a static scene. */
    @Test
    fun staticPeriodicSceneDoesNotRunAway() {
        val f = meter.flow(periodicThumb(1, 0), periodicThumb(2, dt))
        assertTrue(f == null || f.globalSpeedPxPerS <= 15.0, "global ${f?.globalSpeedPxPerS} valid ${f?.validFraction}")
        val noPenalty = MotionMeter(MotionTuning(offsetPenalty = 0.0, neighbourAgreement = 0)).flow(periodicThumb(1, 0), periodicThumb(2, dt))
        assertTrue(noPenalty != null && noPenalty.globalSpeedPxPerS > 100.0, "scenario no longer reproduces the failure without the penalty")
    }

    /** Pure noise has no distinct best match: tiles that pass the texture and distance gates must still be rejected. */
    @Test
    fun noiseOnlyTilesAreRejectedByDistinctGate() {
        fun noise(seed: Long, ts: Long): Thumbnail {
            val r = Random(seed)
            return Thumbnail(512, 384, FloatArray(512 * 384) { (60 + 10 * r.nextGaussian()).toFloat() }, ts)
        }
        val a = noise(1, 0)
        val b = noise(2, dt)
        val loose = MotionTuning(textureRatio = 0.9)
        assertNull(MotionMeter(loose).flow(a, b))
        val ungated = MotionMeter(loose.copy(distinctRatio = 1e9, neighbourAgreement = 0)).flow(a, b)
        assertNotNull(ungated, "scenario no longer reproduces the failure without the distinctness gate")
    }

    /** A noise-free ramp has distance 0 at every offset after mean removal: not a match, whatever the true shift. */
    @Test
    fun noiseFreeRampIsIndistinct() {
        fun ramp(sx: Int, sy: Int, ts: Long) = Thumbnail(512, 384, FloatArray(512 * 384) { i -> 8f * (i % 512 - sx) + 4f * (i / 512 - sy) }, ts)
        // Only the 52 border tiles of the 16x12 grid may be valid: their clamped samples break the plateau, interior tiles must not.
        val f = meter.flow(ramp(0, 0, 0), ramp(3, 1, dt))
        assertTrue(f == null || f.validTiles <= 52, "interior tiles valid: ${f?.validTiles}")
    }

    /** Pins the reach of the coarse-level penalty: 16 thumbnail px per frame (480 px/s) must still be tracked. */
    @Test
    fun largeShiftWithinReachIsTracked() {
        val a = SyntheticRaw.thumb(1024, 768, 0.0, 0.0, 3.0, 1, 0)
        val b = SyntheticRaw.thumb(1024, 768, 64.0, 0.0, 3.0, 2, dt)
        near(480.0, assertNotNull(meter.flow(a, b)).globalSpeedPxPerS, 0.1)
    }

    @Test
    fun brightnessStepBetweenFramesIsIgnored() {
        val a = SyntheticRaw.thumb(1024, 768, 0.0, 0.0, 3.0, 1, 0)
        val raw = SyntheticRaw.thumb(1024, 768, 16.0, -8.0, 3.0, 2, dt)
        val b = Thumbnail(raw.width, raw.height, FloatArray(raw.pixels.size) { raw.pixels[it] + 30f }, raw.timestampNs)
        near(134.16, assertNotNull(meter.flow(a, b)).subjectSpeedPxPerS, 0.10)
        // Without mean removal the step alone would cost 30 DN of distance per sample, far above the 2.5 x gate limit.
        assertTrue(30.0 > MotionTuning().matchSadFactor * maxOf(meter.noiseSigma(b), MotionTuning().sigmaFloor))
    }

    @Test
    fun noiseSigma() {
        val r = Random(3)
        val px = FloatArray(256 * 192) { (100 + 10 * r.nextGaussian()).toFloat() }
        val s = meter.noiseSigma(Thumbnail(256, 192, px, 0))
        assertEquals(10.0, s, 0.5)
    }
}

class MotionMeterFastPathTest {
    private val dt = SyntheticRaw.DT_NS

    private fun assertSame(ref: FlowEstimate?, fast: FlowEstimate?, label: String) {
        assertEquals(ref == null, fast == null, "$label: null mismatch")
        if (ref == null || fast == null) return
        assertEquals(ref.validTiles, fast.validTiles, "$label tiles")
        assertEquals(ref.subjectSpeedPxPerS, fast.subjectSpeedPxPerS, 1e-6 * maxOf(1.0, ref.subjectSpeedPxPerS), "$label subject")
        assertEquals(ref.globalSpeedPxPerS, fast.globalSpeedPxPerS, 1e-6 * maxOf(1.0, ref.globalSpeedPxPerS), "$label global")
        assertEquals(ref.noiseSigma, fast.noiseSigma, 0.0)
    }

    @Test
    fun summedAreaDistanceMatchesReferenceOnSyntheticScenes() {
        val scenes = listOf(
            Triple(16.0, -8.0, 0.0), Triple(6.0, 0.0, 15.0), Triple(-30.0, 22.0, 5.0), Triple(0.0, 0.0, 15.0), Triple(64.0, 0.0, 3.0),
        )
        for ((i, sc) in scenes.withIndex()) {
            val a = SyntheticRaw.thumb(1024, 768, 0.0, 0.0, sc.third, 1, 0)
            val b = SyntheticRaw.thumb(1024, 768, sc.first, sc.second, sc.third, 2, dt)
            val ref = MotionMeter().also { it.referenceDistance = true }.flow(a, b)
            assertSame(ref, MotionMeter().flow(a, b), "scene $i")
        }
        val region = SyntheticRaw.Region(384, 256, 640, 512, 40.0, 0.0)
        val a = SyntheticRaw.thumb(1024, 768, 0.0, 0.0, 0.0, 1, 0)
        val b = SyntheticRaw.thumb(1024, 768, 0.0, 0.0, 0.0, 2, dt, region)
        assertSame(MotionMeter().also { it.referenceDistance = true }.flow(a, b), MotionMeter().flow(a, b), "moving subject")
    }

    @Test
    fun minKeptTilesGivesNull() {
        val a = SyntheticRaw.thumb(1024, 768, 0.0, 0.0, 5.0, 1, 0)
        val b = SyntheticRaw.thumb(1024, 768, 16.0, -8.0, 5.0, 2, dt)
        val kept = assertNotNull(MotionMeter().flow(a, b)).validTiles
        assertNotNull(MotionMeter(MotionTuning(minKeptTiles = kept)).flow(a, b))
        assertNull(MotionMeter(MotionTuning(minKeptTiles = kept + 1)).flow(a, b))
        assertEquals(3, MotionTuning().minKeptTiles)
    }
}

class MotionMeterTimingTest {
    @Test
    fun bigFrameTiming() {
        val a = SyntheticRaw.frame(4096, 3072, 0.0, 0.0, 5.0, 1)
        val b = SyntheticRaw.frame(4096, 3072, 16.0, -8.0, 5.0, 2)
        val ta = MotionThumbnail.fromRaw16(a, 4096, 3072, SyntheticRaw.black, 0)
        for (mode in listOf(true, false)) {
            val m = MotionMeter()
            m.referenceDistance = mode
            val times = ArrayList<Long>()
            for (k in 0 until 25) {
                val t0 = System.nanoTime()
                val tb = MotionThumbnail.fromRaw16(b, 4096, 3072, SyntheticRaw.black, SyntheticRaw.DT_NS)
                m.flow(ta, tb)
                if (k >= 10) times.add((System.nanoTime() - t0) / 1_000_000)
            }
            println("TIMING steady-state fromRaw16 + flow, reference=$mode: median ${times.sorted()[times.size / 2]} ms of ${times.size} after 10 warm-up (4096x3072 raw)")
        }
    }
}

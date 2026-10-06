package com.edgecam.core.stats

import java.nio.ShortBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RawStatsTest {
    private fun frame(w: Int, h: Int, f: (Int) -> Int) = RawFrame(w, h, ShortBuffer.wrap(ShortArray(w * h) { f(it).toShort() }))
    private fun plane(w: Int, h: Int, f: (Int) -> Int) = Plane(w, h, IntArray(w * h, f))

    @Test fun patchPlanes_splitsCfaPositions_andReadsUnsigned() {
        val p = RawStats.patchPlanes(frame(4, 4) { it }, 0, 0, 4, 4)
        assertContentEquals(intArrayOf(0, 2, 8, 10), p[0].values)
        assertContentEquals(intArrayOf(1, 3, 9, 11), p[1].values)
        assertContentEquals(intArrayOf(4, 6, 12, 14), p[2].values)
        assertContentEquals(intArrayOf(5, 7, 13, 15), p[3].values)
        assertEquals(65535, RawStats.patchPlanes(frame(2, 2) { 0xFFFF }, 0, 0, 2, 2)[0].values[0])
    }

    @Test fun centreOrigin_isCentredAndEven() {
        assertEquals(1792 to 1280, RawStats.centreOrigin(4096, 3072, 512))
        assertEquals(1798 to 1288, RawStats.centreOrigin(4110, 3088, 512))
    }

    @Test fun temporalVariance_averagesPerPixelVariance() {
        val planes = listOf(0, 2, 4).map { v -> Plane(2, 1, intArrayOf(v, 10)) }
        assertEquals(2.0, RawStats.temporalVariance(planes), 1e-9)
    }

    @Test fun temporalVarianceDetrended_ignoresPerFrameOffsets() {
        val noise = listOf(intArrayOf(3, 7, 1, 9), intArrayOf(5, 2, 8, 4), intArrayOf(6, 6, 0, 3))
        val original = noise.map { Plane(2, 2, it.map { v -> 100 + v }.toIntArray()) }
        val offsets = listOf(0, 25, -12)
        val shifted = noise.mapIndexed { k, n -> Plane(2, 2, n.map { v -> 100 + v + offsets[k] }.toIntArray()) }
        val expected = RawStats.temporalVarianceDetrended(original)
        assertTrue(expected > 0.0)
        assertEquals(expected, RawStats.temporalVarianceDetrended(shifted), 1e-9)
        assertTrue(RawStats.temporalVariance(shifted) > expected + 50)
    }

    @Test fun temporalVarianceDetrended_offsetOnlyFramesHaveZeroVariance() {
        val planes = listOf(0, 10, 20).map { o -> Plane(2, 1, intArrayOf(50 + o, 70 + o)) }
        assertEquals(0.0, RawStats.temporalVarianceDetrended(planes), 1e-9)
    }

    @Test fun temporalVarianceDetrended_needsTwoPlanes() {
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            RawStats.temporalVarianceDetrended(listOf(Plane(1, 1, intArrayOf(1))))
        }
    }

    @Test fun neighbourCorrelation_detectsSignAndDegenerateInput() {
        val zero = plane(8, 8) { 0 }
        assertEquals(-1.0, RawStats.neighbourCorrelation(plane(8, 8) { if (it % 2 == 0) 1 else -1 }, zero, 1, 0), 1e-9)
        assertEquals(1.0, RawStats.neighbourCorrelation(plane(8, 8) { it / 8 }, zero, 1, 0), 1e-9)
        assertTrue(RawStats.neighbourCorrelation(plane(8, 8) { 7 }, zero, 1, 0).isNaN())
    }

    @Test fun emptyBinShare_countsGaps() {
        assertEquals(5.0 / 11.0, RawStats.emptyBinShare(listOf(plane(100, 10) { 100 + 2 * (it % 6) })), 1e-9)
        assertEquals(0.0, RawStats.emptyBinShare(listOf(plane(100, 10) { 100 + it % 6 })), 1e-9)
    }

    @Test fun robustSigma_usesMad() {
        assertEquals(1.4826, RawStats.robustSigma(intArrayOf(1, 2, 3, 4, 100)), 1e-9)
    }

    @Test fun hotPixelCount_needsPersistence() {
        val base = { i: Int -> 63 + i % 3 }
        val persistent = setOf(5, 500, 5000)
        val frames = (0 until 3).map { n -> plane(100, 100) { i -> if (i in persistent || (n == 0 && i == 42)) 200 else base(i) } }
        assertEquals(3, RawStats.hotPixelCount(frames))
        assertEquals(0, RawStats.hotPixelCount((0 until 3).map { plane(100, 100) { 64 } }))
    }

    @Test fun predictedVarianceDn_scalesNoiseProfile() {
        assertEquals(46.9037, RawStats.predictedVarianceDn(1e-4, 1e-6, 479.5, 959.0), 1e-3)
    }
}

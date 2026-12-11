package com.edgecam.core.night

import com.edgecam.core.GyroSample
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GyroMotionTest {
    private fun samples(x: Float, y: Float, z: Float) = (0 until 400).map { GyroSample(it * 2_500_000L, x, y, z) }

    @Test fun focal() = assertEquals(2780.0, GyroMotion.focalPx(5.56f, 8.224f, 4112), 1e-3)

    @Test fun xy() = assertEquals(27.8, GyroMotion.speedPxPerS(samples(0.01f, 0f, 0f), 0, 1_000_000_000, 2780.0, 2560.0)!!, 1e-4)

    @Test fun roll() = assertEquals(128.0, GyroMotion.speedPxPerS(samples(0f, 0f, 0.1f), 0, 1_000_000_000, 2780.0, 2560.0)!!, 1e-3)

    @Test fun outsideIgnored() {
        val s = samples(0.01f, 0f, 0f) + GyroSample(500_000_000, 5f, 5f, 5f).let { emptyList() } +
            listOf(GyroSample(-1, 9f, 9f, 9f), GyroSample(2_000_000_000, 9f, 9f, 9f))
        assertEquals(27.8, GyroMotion.speedPxPerS(s, 0, 1_000_000_000, 2780.0, 2560.0)!!, 1e-4)
        assertNull(GyroMotion.speedPxPerS(s, 5_000_000_000, 6_000_000_000, 2780.0, 2560.0))
    }
}

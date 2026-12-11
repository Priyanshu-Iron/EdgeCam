package com.edgecam.core.night

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MotionEstimatorTest {
    private fun flow(subject: Double, global: Double = subject) = FlowEstimate(subject, global, 0.9, 1.0, 9, 10)

    @Test
    fun flowHistory() {
        val e = MotionEstimator(MotionTuning(), 0.3)
        var m = e.current()
        for (i in 0 until 7) m = e.update(flow(10.0 * (i + 1)), i * 100_000_000L, null)
        assertEquals(60.0, m.speedPxPerS); assertEquals(MotionSource.FLOW, m.source)
        m = e.update(null, 600_000_000L + 2_500_000_000L, 50.0)
        assertEquals(MotionSource.GYRO, m.source); assertEquals(15.0, m.speedPxPerS, 1e-9)
        assertEquals(50.0, m.gyroPxPerS)
    }

    @Test
    fun still() {
        var m = MotionEstimator(MotionTuning(), 0.3).update(flow(20.0, 3.0), 0, 5.0)
        assertTrue(m.still); assertEquals(20.0, m.speedPxPerS)
        m = MotionEstimator(MotionTuning(), 0.3).update(flow(20.0, 12.0), 0, 5.0)
        assertFalse(m.still)
        m = MotionEstimator(MotionTuning(), 0.3).update(flow(20.0, 3.0), 0, 9.0)
        assertFalse(m.still)
        m = MotionEstimator(MotionTuning(), 0.3).update(null, 0, 5.0)
        assertTrue(m.still); assertEquals(1.0, m.speedPxPerS); assertEquals(MotionSource.GYRO, m.source)
    }

    @Test
    fun nothing() {
        val e = MotionEstimator(MotionTuning(), 1.0)
        val m = e.update(null, 0, null)
        assertEquals(30.0, m.speedPxPerS); assertEquals(MotionSource.NONE, m.source); assertFalse(m.still)
        assertEquals(m, MotionEstimator(MotionTuning(), 1.0).current())
    }
}

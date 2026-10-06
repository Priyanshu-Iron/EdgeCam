package com.edgecam.camera.probe.tests

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReferenceBracketTest {
    @Test
    fun withinTenPercent_averages() {
        val b = bracketReference(100.0, 109.0)
        assertEquals(104.5, b.referenceSignal!!, 1e-9)
        assertNull(b.reason)
    }

    @Test
    fun exactlyTenPercentOfAverage_isSteady() {
        // Average 100, difference 10: not more than 10% of the average.
        assertEquals(100.0, bracketReference(95.0, 105.0).referenceSignal!!, 1e-9)
    }

    @Test
    fun overTenPercent_isSceneNotSteady() {
        val b = bracketReference(100.0, 111.0)
        assertNull(b.referenceSignal)
        assertEquals("scene not steady", b.reason)
        assertEquals("scene not steady", bracketReference(111.0, 100.0).reason)
    }

    @Test
    fun nonFinite_isMeasurementInvalid() {
        listOf(Double.NaN to 100.0, 100.0 to Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY to Double.NaN).forEach { (a, b) ->
            val r = bracketReference(a, b)
            assertNull(r.referenceSignal)
            assertEquals("measurement invalid", r.reason)
        }
    }

    @Test
    fun bothZero_isSteadyAtZero() {
        assertEquals(0.0, bracketReference(0.0, 0.0).referenceSignal!!, 0.0)
    }
}

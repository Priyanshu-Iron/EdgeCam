package com.edgecam.core.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExposureSolverTest {
    @Test fun solves() {
        assertEquals(20_000_000L, ExposureSolver.exposureFor(0.40, 0.20, 10_000_000, 18_500, 2_000_000_000))
        assertEquals(2_000_000_000L, ExposureSolver.exposureFor(0.75, 0.001, 10_000_000, 18_500, 2_000_000_000))
        assertEquals(18_500L, ExposureSolver.exposureFor(0.001, 0.9, 10_000_000, 18_500, 2_000_000_000))
    }

    @Test fun unusableMeterGivesNull() {
        assertNull(ExposureSolver.exposureFor(0.4, 0.0, 10_000_000, 18_500, 2_000_000_000))
        assertNull(ExposureSolver.exposureFor(0.4, Double.NaN, 10_000_000, 18_500, 2_000_000_000))
    }

    @Test fun tolerance() {
        assertTrue(ExposureSolver.withinTolerance(0.40, 0.24))
        assertTrue(ExposureSolver.withinTolerance(0.40, 0.56))
        assertFalse(ExposureSolver.withinTolerance(0.40, 0.23))
        assertFalse(ExposureSolver.withinTolerance(0.40, 0.57))
        assertTrue(ExposureSolver.withinTolerance(1.0, 1.4))
        assertTrue(ExposureSolver.withinTolerance(1.0, 0.6))
    }

    @Test fun routes() {
        assertEquals(ExposureRoute.STANDARD, ExposureSolver.route(249_986_056, 249_986_056))
        assertEquals(ExposureRoute.VENDOR_E, ExposureSolver.route(249_986_057, 249_986_056))
    }
}

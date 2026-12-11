package com.edgecam.core.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationPlanTest {
    @Test fun isosAreClippedToRange() {
        assertEquals(CalibrationPlan.NOISE_ISOS, CalibrationPlan.isos(CalibrationPlan.NOISE_ISOS, 100, 25600))
        assertEquals(listOf(100, 200, 400, 800, 1600, 3200, 6400), CalibrationPlan.isos(CalibrationPlan.NOISE_ISOS, 100, 6400))
    }

    @Test fun ladderExposures() {
        assertEquals(
            listOf(
                100_000_000L to ExposureRoute.STANDARD, 249_986_056L to ExposureRoute.STANDARD,
                1_000_000_000L to ExposureRoute.VENDOR_E, 1_999_888_448L to ExposureRoute.VENDOR_E,
            ),
            CalibrationPlan.ladderExposures(249_986_056, 1_999_888_448, true),
        )
        assertEquals(
            listOf(100_000_000L to ExposureRoute.STANDARD, 249_986_056L to ExposureRoute.STANDARD),
            CalibrationPlan.ladderExposures(249_986_056, 1_999_888_448, false),
        )
        assertEquals(
            listOf(100_000_000L to ExposureRoute.STANDARD, 249_986_056L to ExposureRoute.STANDARD),
            CalibrationPlan.ladderExposures(249_986_056, 249_986_056, true),
        )
    }

    @Test fun darkSession() {
        val sets = CalibrationPlan.darkSession(100, 25600, 249_986_056, 1_999_888_448, true)
        assertEquals(22, sets.size)
        assertEquals(9, sets.count { it.kind == SetKind.DARK })
        assertEquals(12, sets.count { it.kind == SetKind.LADDER })
        val hq = sets.single { it.kind == SetKind.DARK_HQ }
        assertEquals(1600, hq.iso)
        assertEquals(1_999_888_448L, hq.exposureNs)
        assertEquals(2, hq.hotPixelMode)
        assertEquals(114, sets.sumOf { it.frames })
        assertEquals(114L * 25_165_824, CalibrationPlan.bytesNeeded(sets, 4096L * 3072 * 2))
    }

    @Test fun flatSession() {
        val sets = CalibrationPlan.flatSession(100, 25600)
        assertEquals(27, sets.size)
        assertEquals(108, sets.sumOf { it.frames })
        assertTrue(sets.all { it.exposureNs == null && it.kind == SetKind.FLAT && it.targetFraction != null })
    }

    @Test fun status() {
        assertEquals(SetStatus.OK, CalibrationPlan.statusFor(4, 4))
        assertEquals(SetStatus.PARTIAL, CalibrationPlan.statusFor(6, 3))
        assertEquals(SetStatus.FAILED, CalibrationPlan.statusFor(6, 2))
    }
}

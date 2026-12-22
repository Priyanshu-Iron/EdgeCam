package com.edgecam.camera.hdr

import com.edgecam.camera.CameraFailure
import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.night.MotionEstimate
import com.edgecam.core.night.MotionSource
import com.edgecam.core.night.NightPlan
import kotlin.test.*
import org.junit.Test

class NightCaptureLogicTest {
    private val frame = ExposurePart(100_000_000, 800)
    private val plan = NightPlan(frame, 5, frame.exposureNs, 500_000_000,
        false, false, false, 1.0, frame.product,
        MotionEstimate(5.0, MotionSource.GYRO, false, null, null, 5.0, 0.0), frame, frame.exposureNs, 100, false)

    @Test fun countdownTracksDeliveredFramesDuringSensorStartup() {
        for (style in com.edgecam.core.night.BurstStyle.entries.filter { it != com.edgecam.core.night.BurstStyle.NIGHT }) {
            val burst = plan.copy(style = style)
            assertEquals(500_000_000L, NightCaptureLogic.remaining(burst, 3_000_000_000L, 0))
            assertEquals(200_000_000L, NightCaptureLogic.remaining(burst, 3_300_000_000L, 3))
            assertEquals(0L, NightCaptureLogic.remaining(burst, 3_500_000_000L, 5))
        }
    }

    @Test fun partialBurstsAndBudget() {
        assertNull(NightCaptureLogic.warning(plan, 5))
        assertEquals("4 of 5 frames arrived", NightCaptureLogic.warning(plan, 4))
        assertFailsWith<CameraFailure> { NightCaptureLogic.warning(plan, 2) }
        assertFailsWith<CameraFailure> { NightCaptureLogic.limited(plan, 2) }
        val reduced = NightCaptureLogic.limited(plan, 4)
        assertEquals(4, reduced.frames)
        assertEquals(400_000_000, reduced.captureNs)
        assertEquals(0L, NightCaptureLogic.remaining(reduced, 600_000_000))
        assertEquals(300_000_000, NightCaptureLogic.remaining(plan, 200_000_000))
        assertEquals("night", NightCaptureLogic.tags(plan)["mode"])
    }
}

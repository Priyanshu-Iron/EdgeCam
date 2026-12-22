package com.edgecam.app.camera

import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.night.MotionEstimate
import com.edgecam.core.night.MotionSource
import com.edgecam.core.night.NightPlan
import kotlin.test.*

class NightUiTest {
    private val frame = ExposurePart(120_000_000L, 800)
    private val plan = NightPlan(frame, 12, frame.exposureNs, 1_440_000_000L,
        true, true, true, 1.0, frame.product,
        MotionEstimate(1.0, MotionSource.GYRO, true, null, null, 1.0, 0.0), frame, frame.exposureNs, 100, false)

    @Test fun labels() {
        assertEquals("12 frames at 1/8 s", NightLabels.plan(plan))
        assertEquals("1/67 s", NightLabels.exposure(15_000_000))
        assertEquals("1.0 s", NightLabels.exposure(1_000_000_000))
        assertEquals("0.0 s", NightLabels.countdown(0))
    }

    @Test fun switchingAndCapture() {
        val logic = CameraUiLogic()
        logic.on(CameraEvent.Opened(false))
        logic.on(CameraEvent.ModeChanged(CaptureMode.NIGHT))
        assertFalse(logic.on(CameraEvent.ShutterPressed))
        logic.on(CameraEvent.NightPlanChanged(plan))
        assertEquals(listOf("Uncalibrated", "On a tripod", "Very dark scene"), logic.state.chips)
        logic.on(CameraEvent.ShutterReady(true))
        assertTrue(logic.on(CameraEvent.ShutterPressed))
        logic.on(CameraEvent.CaptureProgress(3, 12, 1_349_000_000))
        assertEquals("Hold still", logic.state.notice)
        assertEquals(12, logic.state.frames)
        assertEquals(0.25f, logic.state.captureFraction)
        assertEquals("1.4 s", logic.state.countdown)
        logic.on(CameraEvent.ShotCaptured)
        assertNull(logic.state.captureFraction)
        assertNull(logic.state.countdown)
        logic.on(CameraEvent.ModeChanged(CaptureMode.HDR))
        logic.on(CameraEvent.NightPlanChanged(plan))
        assertTrue(logic.state.planLabel.startsWith("8 frames"))
        assertNull(logic.state.duration)
    }

    @Test fun eachModeUsesOnlyItsOwnPlan() {
        val logic = CameraUiLogic()
        for (mode in listOf(CaptureMode.SUPER_RES, CaptureMode.ASTRO)) {
            logic.on(CameraEvent.ModeChanged(mode))
            logic.on(CameraEvent.NightPlanChanged(plan))
            assertNull(logic.state.duration)
            logic.on(CameraEvent.NightPlanChanged(plan.copy(style = requireNotNull(mode.style))))
            assertEquals("12 frames at 1/8 s", logic.state.planLabel)
            assertNotNull(logic.state.duration)
            assertFalse(mode.supportsRaw)
            logic.on(CameraEvent.ShutterReady(true))
            assertTrue(logic.on(CameraEvent.ShutterPressed))
            logic.on(CameraEvent.CaptureProgress(1, 4, 500_000_000))
            assertEquals(0.25f, logic.state.captureFraction)
            logic.on(CameraEvent.ShotCaptured)
        }
        assertEquals(CaptureMode.SUPER_RES, CaptureMode.NIGHT.adjacent(1))
        assertEquals(CaptureMode.ASTRO, CaptureMode.ASTRO.adjacent(1))
    }
}

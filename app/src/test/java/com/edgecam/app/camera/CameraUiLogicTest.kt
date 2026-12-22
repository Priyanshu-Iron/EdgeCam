package com.edgecam.app.camera

import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.HdrPlan
import com.edgecam.core.hdr.HdrSettings
import com.edgecam.core.jobs.JobInput
import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.jobs.JobState
import com.edgecam.core.jobs.JobTimings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CameraUiLogicTest {
    private fun plan(long: Boolean = false, darker: Boolean = false, limited: Boolean = false) = HdrPlan(
        base = ExposurePart(10_000_000, 100),
        long = if (long) ExposurePart(40_000_000, 100) else null,
        frameDurationNs = 33_333_333,
        longFrameDurationNs = if (long) 40_000_000 else null,
        autoProduct = 4e9,
        underexposureStops = 2.0,
        previewBoost = 400,
        viewfinderDarker = darker,
        exposureLimited = limited,
    )

    @Test
    fun pressInReadyStartsCapture() {
        val logic = CameraUiLogic()
        assertTrue(logic.on(CameraEvent.ShutterPressed))
        assertEquals(ShutterState.Capturing, logic.state.shutter)
        assertFalse(logic.on(CameraEvent.ShutterPressed))
        assertEquals(ShutterState.Capturing, logic.state.shutter)
    }

    @Test
    fun blockedUntilPoolFree() {
        val logic = CameraUiLogic()
        assertTrue(logic.on(CameraEvent.ShutterPressed))
        logic.on(CameraEvent.ShutterReady(false))
        logic.on(CameraEvent.ShotCaptured)
        assertEquals(ShutterState.Blocked("Processing previous photo"), logic.state.shutter)
        assertFalse(logic.on(CameraEvent.ShutterPressed))
        assertEquals(ShutterState.Blocked("Processing previous photo"), logic.state.shutter)
        logic.on(CameraEvent.ShutterReady(true))
        assertEquals(ShutterState.Ready, logic.state.shutter)
    }

    @Test
    fun readyFalseWhileReadyBlocks() {
        val logic = CameraUiLogic()
        logic.on(CameraEvent.ShutterReady(false))
        assertEquals(ShutterState.Blocked("Processing previous photo"), logic.state.shutter)
        assertFalse(logic.on(CameraEvent.ShutterPressed))
    }

    @Test
    fun shotCapturedWithPoolFreeIsReady() {
        val logic = CameraUiLogic()
        logic.on(CameraEvent.ShutterReady(true))
        logic.on(CameraEvent.ShutterPressed)
        logic.on(CameraEvent.ShotCaptured)
        assertEquals(ShutterState.Ready, logic.state.shutter)
    }

    @Test
    fun chipsInOrder() {
        val logic = CameraUiLogic()
        logic.on(CameraEvent.Opened(calibrated = false))
        logic.on(CameraEvent.PlanChanged(plan(darker = true, limited = true)))
        logic.on(CameraEvent.Thermal(3))
        assertEquals(
            listOf("Uncalibrated", "Photo will be brighter", "Very dark scene", "Phone is hot"),
            logic.state.chips,
        )
        logic.on(CameraEvent.Thermal(2))
        assertEquals(
            listOf("Uncalibrated", "Photo will be brighter", "Very dark scene"),
            logic.state.chips,
        )
        logic.on(CameraEvent.Opened(calibrated = true))
        logic.on(CameraEvent.PlanChanged(plan()))
        assertEquals(emptyList(), logic.state.chips)
    }

    @Test
    fun planLabel() {
        val logic = CameraUiLogic()
        logic.on(CameraEvent.SettingsChanged(HdrSettings(baseFrames = 8)))
        logic.on(CameraEvent.PlanChanged(plan(long = true)))
        assertEquals("8 frames + 1 long", logic.state.planLabel)
        logic.on(CameraEvent.PlanChanged(plan(long = false)))
        assertEquals("8 frames", logic.state.planLabel)
        logic.on(CameraEvent.SettingsChanged(HdrSettings(baseFrames = 12, keepRaw = true)))
        assertEquals("12 frames", logic.state.planLabel)
        assertTrue(logic.state.keepRaw)
    }

    @Test
    fun thumbnail() {
        val logic = CameraUiLogic()
        assertEquals(ThumbState.None, logic.state.thumbnail)
        logic.on(CameraEvent.JobsChanged(2, null, null))
        assertEquals(ThumbState.Processing(2), logic.state.thumbnail)
        logic.on(CameraEvent.JobsChanged(0, "content://x", null))
        assertEquals(ThumbState.Done("content://x"), logic.state.thumbnail)
        logic.on(CameraEvent.JobsChanged(0, null, "bad"))
        assertEquals(ThumbState.Failed("bad"), logic.state.thumbnail)
    }

    @Test
    fun shotFailedChip() {
        val logic = CameraUiLogic()
        logic.on(CameraEvent.ShutterPressed)
        logic.on(CameraEvent.ShotFailed("no frames"))
        assertEquals(ShutterState.Ready, logic.state.shutter)
        assertEquals(listOf("Last photo failed"), logic.state.chips)
        logic.on(CameraEvent.JobsChanged(0, "content://y", null))
        assertEquals(emptyList(), logic.state.chips)
    }

    @Test
    fun failedChipStaysUntilANewSuccess() {
        val logic = CameraUiLogic()
        logic.on(CameraEvent.JobsChanged(0, "content://old", null))
        logic.on(CameraEvent.ShotFailed("no frames"))
        // The same old photo again is not a new success.
        logic.on(CameraEvent.JobsChanged(0, "content://old", null))
        assertEquals(listOf("Last photo failed"), logic.state.chips)
        // A failed job sets the chip; the thumbnail keeps the last saved photo.
        logic.on(CameraEvent.JobsChanged(0, "content://new", null))
        assertEquals(emptyList(), logic.state.chips)
        logic.on(CameraEvent.JobsChanged(0, "content://new", "pipeline refused the burst"))
        assertEquals(listOf("Last photo failed"), logic.state.chips)
        assertEquals(ThumbState.Done("content://new"), logic.state.thumbnail)
    }

    @Test
    fun iconRotation() {
        val logic = CameraUiLogic()
        logic.on(CameraEvent.OrientationChanged(90))
        assertEquals(270, logic.state.iconRotation)
        logic.on(CameraEvent.OrientationChanged(-1))
        assertEquals(0, logic.state.iconRotation)
    }

    @Test
    fun openFailed() {
        val logic = CameraUiLogic()
        logic.on(CameraEvent.OpenFailed("This camera has no RAW stream"))
        assertEquals(ShutterState.Unavailable("This camera has no RAW stream"), logic.state.shutter)
        assertFalse(logic.on(CameraEvent.ShutterPressed))
        // Pool readiness does not revive a camera that failed to open; a successful open does.
        logic.on(CameraEvent.ShutterReady(true))
        assertEquals(ShutterState.Unavailable("This camera has no RAW stream"), logic.state.shutter)
        logic.on(CameraEvent.Opened(calibrated = true))
        assertEquals(ShutterState.Blocked(CameraUiLogic.OPENING), logic.state.shutter, "the ring is still filling")
        logic.on(CameraEvent.ShutterReady(true))
        assertEquals(ShutterState.Ready, logic.state.shutter)
    }

    @Test
    fun uncalibratedChipFollowsTheNewestJob() {
        val logic = CameraUiLogic()
        logic.on(CameraEvent.Opened(calibrated = true))
        assertEquals(emptyList(), logic.state.chips)
        logic.on(CameraEvent.CalibrationOutcome("refused: calibration does not match this camera; processed uncalibrated"))
        assertEquals(listOf("Uncalibrated"), logic.state.chips)
        logic.on(CameraEvent.CalibrationOutcome("store"))
        assertEquals(emptyList(), logic.state.chips)
        logic.on(CameraEvent.CalibrationOutcome("none"))
        assertEquals(listOf("Uncalibrated"), logic.state.chips)
        logic.on(CameraEvent.CalibrationOutcome(null))
        assertEquals(emptyList(), logic.state.chips)
        // Either source is enough: a store that failed to load at open shows the chip even after a "store" job.
        logic.on(CameraEvent.Opened(calibrated = false))
        logic.on(CameraEvent.CalibrationOutcome("store"))
        assertEquals(listOf("Uncalibrated"), logic.state.chips)
    }

    @Test
    fun calibrationOutcomeOfTheNewestFinishedJobOfThisCamera() {
        fun rec(id: String, at: Long, camera: String, state: JobState, calibration: String?) = JobRecord(
            jobId = id, createdAtMs = at, state = state, cameraId = camera, input = JobInput("memory"), hotPath = "memory",
            paramsJson = "{}", rotationDegrees = 90, keepRaw = false, keepInputBurst = false, calibrationDir = "/store/0",
            calibration = calibration,
        )
        val jobs = listOf(
            rec("e", 5, "0", JobState.RUNNING, null),
            rec("d", 4, "2", JobState.DONE, "none"),
            rec("c", 3, "0", JobState.FAILED, "refused: schema 2; processed uncalibrated"),
            rec("b", 2, "0", JobState.DONE, "store"),
        )
        assertEquals("refused: schema 2; processed uncalibrated", CameraUiLogic.calibrationOutcome(jobs, "0"))
        assertEquals("none", CameraUiLogic.calibrationOutcome(jobs, "2"))
        assertEquals(null, CameraUiLogic.calibrationOutcome(jobs, "5"))
    }

    @Test
    fun calibratedOpenSetsABaseline_olderUncalibratedJobsNoLongerShowTheChip() {
        // Final review T13: the user calibrates after an uncalibrated photo; the next calibrated open clears the chip.
        fun rec(id: String, at: Long, calibration: String?) = JobRecord(
            jobId = id, createdAtMs = at, state = JobState.DONE, cameraId = "0", input = JobInput("memory"),
            hotPath = "memory", paramsJson = "{}", rotationDegrees = 90, keepRaw = false, keepInputBurst = false,
            calibrationDir = null, calibration = calibration,
        )
        val old = listOf(rec("a", 1_000, "none"))
        assertEquals("none", CameraUiLogic.calibrationOutcome(old, "0"), "no baseline: the newest job decides")

        // Loaded at open: the baseline is the open time (or a newer job's createdAt); older jobs are ignored.
        val baseline = CameraUiLogic.calibrationBaseline(old, openMs = 2_000, loaded = true)
        assertEquals(2_000L, baseline)
        assertEquals(null, CameraUiLogic.calibrationOutcome(old, "0", baseline))
        val logic = CameraUiLogic()
        logic.on(CameraEvent.Opened(calibrated = true))
        logic.on(CameraEvent.CalibrationOutcome(CameraUiLogic.calibrationOutcome(old, "0", baseline)))
        assertEquals(emptyList(), logic.state.chips)

        // A job after the baseline counts again, refused or not; one at the baseline does not.
        assertEquals(null, CameraUiLogic.calibrationOutcome(listOf(rec("b", 2_000, "none")) + old, "0", baseline))
        val refused = listOf(rec("c", 2_001, "refused: schema 2; processed uncalibrated")) + old
        assertEquals("refused: schema 2; processed uncalibrated", CameraUiLogic.calibrationOutcome(refused, "0", baseline))

        // A job clock ahead of the open time: the newest job's createdAt is the baseline.
        assertEquals(5_000L, CameraUiLogic.calibrationBaseline(listOf(rec("d", 5_000, "none")), openMs = 2_000, loaded = true))
        // The store did not load: no baseline, and the open itself shows the chip.
        assertEquals(null, CameraUiLogic.calibrationBaseline(old, openMs = 2_000, loaded = false))
        assertEquals("none", CameraUiLogic.calibrationOutcome(old, "0", null))
    }

    @Test
    fun closedSessionIsNotReady() {
        val logic = CameraUiLogic()
        logic.on(CameraEvent.Opened(calibrated = false))
        logic.on(CameraEvent.PlanChanged(plan(long = true, darker = true, limited = true)))
        logic.on(CameraEvent.Closed)
        assertEquals(ShutterState.Blocked(CameraUiLogic.OPENING), logic.state.shutter)
        assertEquals(emptyList(), logic.state.chips)
        assertEquals("8 frames", logic.state.planLabel)
        logic.on(CameraEvent.ShutterReady(true))
        assertEquals(ShutterState.Blocked(CameraUiLogic.OPENING), logic.state.shutter)
        assertFalse(logic.on(CameraEvent.ShutterPressed))
        logic.on(CameraEvent.Opened(calibrated = true))
        assertEquals(ShutterState.Blocked(CameraUiLogic.OPENING), logic.state.shutter, "an old session's readiness does not carry over")
        logic.on(CameraEvent.ShutterReady(true))
        assertEquals(ShutterState.Ready, logic.state.shutter)
    }

    @Test
    fun afterOpen_notReadyUntilTheRingHasFrames() {
        // Final review m3: right after open the ring is empty; a press would only fail with "no frames".
        val logic = CameraUiLogic()
        logic.on(CameraEvent.Closed)
        logic.on(CameraEvent.Opened(calibrated = true))
        assertEquals(ShutterState.Blocked(CameraUiLogic.OPENING), logic.state.shutter)
        assertFalse(logic.on(CameraEvent.ShutterPressed))
        logic.on(CameraEvent.ShutterReady(false)) // the camera's first value: ring still empty
        assertEquals(ShutterState.Blocked(CameraUiLogic.OPENING), logic.state.shutter)
        logic.on(CameraEvent.ShutterReady(true))
        assertEquals(ShutterState.Ready, logic.state.shutter)
        // Later, a pool shortage is the usual "Processing previous photo".
        logic.on(CameraEvent.ShutterReady(false))
        assertEquals(ShutterState.Blocked(CameraUiLogic.PROCESSING_PREVIOUS), logic.state.shutter)
    }

    @Test
    fun openedDoesNotEndACaptureInFlight() {
        val logic = CameraUiLogic()
        assertTrue(logic.on(CameraEvent.ShutterPressed))
        logic.on(CameraEvent.Opened(calibrated = true))
        assertEquals(ShutterState.Capturing, logic.state.shutter)
        logic.on(CameraEvent.ShutterReady(true))
        logic.on(CameraEvent.ShotCaptured)
        assertEquals(ShutterState.Ready, logic.state.shutter)
    }

    @Test
    fun captureEndingAfterCloseIsNotReady() {
        val logic = CameraUiLogic()
        assertTrue(logic.on(CameraEvent.ShutterPressed))
        logic.on(CameraEvent.Closed)
        assertEquals(ShutterState.Capturing, logic.state.shutter)
        logic.on(CameraEvent.ShotCaptured)
        assertEquals(ShutterState.Blocked(CameraUiLogic.OPENING), logic.state.shutter)
    }

    @Test
    fun openFailedResetsPlanAndCalibrationAndSurvivesClose() {
        val logic = CameraUiLogic()
        logic.on(CameraEvent.Opened(calibrated = false))
        logic.on(CameraEvent.PlanChanged(plan(darker = true, limited = true)))
        logic.on(CameraEvent.OpenFailed("camera disconnected"))
        assertEquals(emptyList(), logic.state.chips)
        logic.on(CameraEvent.Closed)
        assertEquals(ShutterState.Unavailable("camera disconnected"), logic.state.shutter)
    }

    @Test
    fun noticeShowsOneStatusAndCountsTheRest() {
        val logic = CameraUiLogic()
        assertEquals(null, logic.state.notice)
        logic.on(CameraEvent.Opened(calibrated = false))
        logic.on(CameraEvent.ShutterReady(true))
        assertEquals("Uncalibrated", logic.state.notice)
        logic.on(CameraEvent.Thermal(3))
        assertEquals("Uncalibrated (+1)", logic.state.notice)
        logic.on(CameraEvent.ShutterReady(false))
        assertEquals(CameraUiLogic.PROCESSING_PREVIOUS, logic.state.notice)
    }

    @Test
    fun shutterMarksFollowThePlan() {
        val logic = CameraUiLogic()
        logic.on(CameraEvent.SettingsChanged(HdrSettings(baseFrames = 12)))
        logic.on(CameraEvent.PlanChanged(plan(long = true)))
        assertEquals(12 to true, logic.state.frames to logic.state.longFrame)
        logic.on(CameraEvent.ModeChanged(CaptureMode.NIGHT))
        assertEquals(null to false, logic.state.frames to logic.state.longFrame)
    }

    @Test
    fun tapToSensor() {
        // A sensor mounted at 90 degrees is shown rotated clockwise by 90 in the portrait view: view (u, v) -> sensor (v, 1 - u).
        assertEquals(0.25f to 0.75f, CameraUiLogic.viewToSensor(0.25f, 0.25f, 90))
        assertEquals(0.25f to 0.25f, CameraUiLogic.viewToSensor(0.25f, 0.25f, 0))
        assertEquals(0.75f to 0.25f, CameraUiLogic.viewToSensor(0.25f, 0.25f, 270))
        assertEquals(0.75f to 0.75f, CameraUiLogic.viewToSensor(0.25f, 0.25f, 180))
    }

    @Test
    fun jobsChangedFromRecords() {
        fun rec(id: String, at: Long, state: JobState, uri: String? = null, error: String? = null) = JobRecord(
            jobId = id, createdAtMs = at, state = state, cameraId = "0", input = JobInput("memory"), hotPath = "memory",
            paramsJson = "{}", rotationDegrees = 90, keepRaw = false, keepInputBurst = false, calibrationDir = null,
            outputUri = uri, error = error,
        )
        // Newest first, as ProcessingHub.jobs publishes them.
        val jobs = listOf(
            rec("c", 3, JobState.RUNNING),
            rec("b", 2, JobState.FAILED, error = "bad"),
            rec("a", 1, JobState.DONE, uri = "content://a"),
        )
        assertEquals(CameraEvent.JobsChanged(1, "content://a", "bad"), CameraUiLogic.jobsEvent(jobs))
        val later = listOf(rec("d", 4, JobState.DONE, uri = "content://d")) + jobs.drop(1)
        assertEquals(CameraEvent.JobsChanged(0, "content://d", null), CameraUiLogic.jobsEvent(later))
        assertEquals(CameraEvent.JobsChanged(0, null, null), CameraUiLogic.jobsEvent(emptyList()))
    }
}

class JobSummaryTest {
    private fun rec(
        calibration: String? = "store",
        ultraHdr: Boolean? = true,
        longFrame: Boolean? = true,
        warnings: List<String> = emptyList(),
        state: JobState = JobState.DONE,
        error: String? = null,
    ) = JobRecord(
        jobId = "20261212-101010-000", createdAtMs = 0, state = state, cameraId = "0", input = JobInput("memory"),
        hotPath = "memory", paramsJson = "{}", rotationDegrees = 90, keepRaw = false, keepInputBurst = false,
        calibrationDir = null, calibration = calibration, ultraHdr = ultraHdr, framesUsed = 8, longFrame = longFrame,
        warnings = warnings, error = error,
        timings = JobTimings(shutterNs = 1_000_000_000, savedNs = 4_250_000_000),
    )

    @Test
    fun goodRecord() {
        val lines = JobSummary.lines(rec())
        assertEquals("20261212-101010-000  done  memory", lines[0])
        assertTrue("shutter to saved 3250 ms" in lines, "$lines")
        assertTrue("Ultra HDR" in lines, "$lines")
        assertTrue("calibration: store" in lines, "$lines")
        assertTrue("frames used: 8, long frame fused" in lines, "$lines")
    }

    @Test
    fun honestyLines() {
        val lines = JobSummary.lines(
            rec(calibration = "none", ultraHdr = false, longFrame = false, warnings = listOf("reduced to 6 frames")),
        )
        assertTrue("not Ultra HDR (SDR JPEG)" in lines, "$lines")
        assertTrue("calibration: none (uncalibrated)" in lines, "$lines")
        assertTrue("frames used: 8, no long frame" in lines, "$lines")
        assertTrue("warning: reduced to 6 frames" in lines, "$lines")
    }

    @Test
    fun failedRecord() {
        val lines = JobSummary.lines(
            rec(state = JobState.FAILED, ultraHdr = null, longFrame = null, error = "input folder missing")
                .copy(framesUsed = null, timings = JobTimings(shutterNs = 1)),
        )
        assertEquals("20261212-101010-000  failed  memory", lines[0])
        assertTrue("error: input folder missing" in lines, "$lines")
        assertFalse(lines.any { it.startsWith("shutter to saved") }, "$lines")
    }
}

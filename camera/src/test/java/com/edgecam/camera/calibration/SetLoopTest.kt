package com.edgecam.camera.calibration

import com.edgecam.camera.CameraFailure
import com.edgecam.core.InsufficientSpaceException
import com.edgecam.core.Verdict
import com.edgecam.core.calibration.CalibrationRunJson
import com.edgecam.core.calibration.CalibrationSetRecord
import com.edgecam.core.calibration.ExposureRoute
import com.edgecam.core.calibration.PlannedSet
import com.edgecam.core.calibration.SetKind
import com.edgecam.core.calibration.SetStatus
import com.edgecam.core.TestResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * I1: the loop every calibration step (DarkNoiseStep, DarkLadderStep through runDarkSets, FlatFieldStep) runs its
 * sets in. A camera error, an exception or a storage refusal mid-step keeps every set captured so far, marked
 * incomplete so Continue retries the step; the retry reuses the usable sets already saved.
 */
class SetLoopTest {
    private val facts = StepFacts(
        format = 32, isoMin = 100, isoMax = 25600, minExposureNs = 10_000, standardMaxNs = 249_986_056L,
        longExposure = LongExposureFacts(1_999_888_448L, vendorRouteE = true, probed = true), bytesPerFrame = 100,
    )
    private val ladder = listOf(100_000_000L, 249_986_056L, 1_000_000_000L, 1_999_888_448L).map {
        PlannedSet(SetKind.LADDER, 1600, it, ExposureRoute.STANDARD, 6)
    }
    private val flats = listOf(0.15, 0.40, 0.75).map { PlannedSet(SetKind.FLAT, 100, null, ExposureRoute.STANDARD, 4, targetFraction = it) }

    private fun record(set: PlannedSet, status: SetStatus = SetStatus.OK, ns: Long = set.exposureNs ?: 5_000_000L) = CalibrationSetRecord(
        set.kind, set.iso, ns, ExposureRoute.STANDARD, targetFraction = set.targetFraction, folder = "f$ns",
        framesRequested = set.frames, framesSaved = set.frames, status = status,
    )

    private class Run(val planned: List<PlannedSet>, val failOn: Int, val failure: Exception) {
        val progress = mutableListOf<List<CalibrationSetRecord>>()
        val captured = mutableListOf<PlannedSet>()
    }

    private fun run(r: Run, reused: Map<Int, CalibrationSetRecord> = emptyMap(), record: (PlannedSet) -> CalibrationSetRecord): TestResult = runBlocking {
        runPlannedSets(facts, r.planned, reused, progress = { r.progress += CalibrationRunJson.sets(TestResult(Verdict.INCONCLUSIVE, evidence = it)) }) { set ->
            if (r.captured.size == r.failOn) throw r.failure
            r.captured += set
            record(set)
        }
    }

    private fun incomplete(t: TestResult) = t.evidence[CalibrationRunJson.INCOMPLETE] == JsonPrimitive(true)

    @Test
    fun cameraErrorOnTheThirdSetKeepsTheFirstTwo() {
        val r = Run(ladder, failOn = 2, failure = CameraFailure(4, "camera device error"))
        val result = run(r) { record(it) }
        assertEquals(Verdict.DOES_NOT_WORK, result.verdict)
        assertEquals("camera device error", result.reason)
        assertEquals(ladder.take(2).map { record(it) }, CalibrationRunJson.sets(result))
        assertEquals(JsonPrimitive(4), result.evidence["errorCode"])
        assertEquals(true, incomplete(result))
        assertEquals(false, CalibrationRunJson.isComplete(result))
        // Progress was saved after each set, so a timeout or a kill would also keep them.
        assertEquals(listOf(1, 2), r.progress.map { it.size })
    }

    @Test
    fun otherExceptionIsInconclusiveAndKeepsSets() {
        val r = Run(flats, failOn = 1, failure = IllegalStateException("no white level"))
        val result = run(r) { record(it) }
        assertEquals(Verdict.INCONCLUSIVE, result.verdict)
        assertEquals("IllegalStateException: no white level", result.reason)
        assertEquals(1, CalibrationRunJson.sets(result).size)
        assertEquals(true, incomplete(result))
    }

    @Test
    fun storageRefusalMidStepKeepsSetsAndIsResumable() {
        val r = Run(ladder, failOn = 3, failure = InsufficientSpaceException(500, 100))
        val result = run(r) { record(it) }
        assertEquals(Verdict.DOES_NOT_WORK, result.verdict)
        assertEquals(3, CalibrationRunJson.sets(result).size)
        assertEquals(JsonPrimitive(500L), result.evidence["neededBytes"])
        assertEquals(true, incomplete(result))
    }

    @Test
    fun cancellationPropagates() {
        val r = Run(ladder, failOn = 1, failure = CancellationException("cancelled"))
        assertFailsWith<CancellationException> { run(r) { record(it) } }
    }

    @Test
    fun finishedLoopIsCompleteAndUsesTheStepVerdict() {
        val r = Run(ladder, failOn = -1, failure = Exception())
        val result = run(r) { record(it) }
        assertEquals(Verdict.WORKS, result.verdict)
        assertEquals(4, CalibrationRunJson.sets(result).size)
        assertEquals(true, CalibrationRunJson.isComplete(result))
    }

    @Test
    fun retryReusesUsableSetsInPlanOrderAndCapturesTheRest() {
        val prior = listOf(record(ladder[0]), record(ladder[1], SetStatus.FAILED), record(ladder[3]))
        val reused = reusableSets(ladder, prior)
        assertEquals(setOf(0, 3), reused.keys)
        val r = Run(ladder, failOn = -1, failure = Exception())
        val result = run(r, reused) { record(it) }
        assertEquals(listOf(ladder[1], ladder[2]), r.captured)
        assertEquals(ladder.map { record(it) }, CalibrationRunJson.sets(result))
        assertEquals(true, CalibrationRunJson.isComplete(result))
    }

    @Test
    fun retryThatFailsAgainStillKeepsReusedSetsNotYetReached() {
        val reused = reusableSets(ladder, listOf(record(ladder[0]), record(ladder[3])))
        val r = Run(ladder, failOn = 0, failure = CameraFailure(null, "camera disconnected"))
        val result = run(r, reused) { record(it) }
        assertEquals(listOf(record(ladder[0]), record(ladder[3])), CalibrationRunJson.sets(result))
        assertEquals(true, incomplete(result))
    }

    @Test
    fun meteredFlatsMatchByLevelNotExposure() {
        val prior = listOf(record(flats[0], ns = 123_456), record(flats[2], SetStatus.OUT_OF_RANGE))
        assertEquals(setOf(0), reusableSets(flats, prior).keys)
        val otherIso = listOf(record(flats[0]).copy(iso = 200))
        assertEquals(emptySet(), reusableSets(flats, otherIso).keys)
    }

    @Test
    fun refusalIsIncomplete() {
        val t = facts.refusal(InsufficientSpaceException(10, 1), emptyList())
        assertEquals(true, incomplete(t))
        assertEquals(JsonObject::class, t.evidence::class)
    }
}

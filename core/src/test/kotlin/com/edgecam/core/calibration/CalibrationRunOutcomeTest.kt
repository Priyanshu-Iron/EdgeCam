package com.edgecam.core.calibration

import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** I5: what the Calibrate tab shows after a run, mapped from the run manifest (CalibrationViewModel shows it as is). */
class CalibrationRunOutcomeTest {
    private val dark = listOf("darkNoise", "darkLadder")

    private fun manifest(vararg steps: Pair<String, TestResult>) = CalibrationRunManifest(
        runId = "2026-12-11_10-00-00", cameraId = "0", appVersion = "1", model = "m", buildFingerprint = "fp",
        createdAt = "t", session = "dark", steps = steps.toMap(),
    )

    private fun rec(status: SetStatus, reason: String? = null) = CalibrationSetRecord(
        SetKind.LADDER, 1600, 2_000_000_000, ExposureRoute.VENDOR_E, folder = "f", framesRequested = 6, framesSaved = 6,
        status = status, reason = reason,
    )

    private fun ok(vararg sets: CalibrationSetRecord) = TestResult(Verdict.WORKS, evidence = CalibrationRunJson.setsEvidence(sets.toList()))

    @Test
    fun allWorksSaysSaved() {
        val o = CalibrationRunOutcome.of(manifest("darkNoise" to ok(rec(SetStatus.OK)), "darkLadder" to ok(rec(SetStatus.OK))), dark)
        assertTrue(o.allWorked)
        assertEquals("Run 2026-12-11_10-00-00 saved. Pull it with tools/pull.sh --calibration-runs.", o.headline)
        assertEquals(listOf("darkNoise" to "works (1 set)", "darkLadder" to "works (1 set)"), o.steps)
    }

    @Test
    fun notDarkIsShown() {
        val notDark = TestResult(Verdict.INCONCLUSIVE, reason = "dark frames are not dark", evidence = CalibrationRunJson.setsEvidence(emptyList()))
        val o = CalibrationRunOutcome.of(manifest("darkNoise" to notDark, "darkLadder" to notDark), dark)
        assertFalse(o.allWorked)
        assertTrue("with problems" in o.headline, o.headline)
        assertEquals("inconclusive: dark frames are not dark (0 sets)", o.steps.toMap()["darkNoise"])
    }

    @Test
    fun insufficientSpaceShowsBytesNeeded() {
        val ev = JsonObject(CalibrationRunJson.setsEvidence(emptyList()) + mapOf(
            "neededBytes" to JsonPrimitive(3_000_000_000L), "availableBytes" to JsonPrimitive(1_000_000_000L),
        ))
        val refusal = TestResult(Verdict.DOES_NOT_WORK, reason = "not enough storage", evidence = CalibrationRunJson.markIncomplete(ev))
        val o = CalibrationRunOutcome.of(manifest("darkNoise" to refusal), dark)
        val line = o.steps.toMap().getValue("darkNoise")
        assertTrue(line.startsWith("does_not_work: not enough storage"), line)
        assertTrue("needs 3000 MB, 1000 MB free" in line, line)
        assertEquals("not run", o.steps.toMap()["darkLadder"])
        assertTrue("Continue" in o.headline, o.headline)
    }

    @Test
    fun cameraErrorIsIncompleteAndKeepsItsSets() {
        val err = TestResult(
            Verdict.DOES_NOT_WORK, reason = "camera device error",
            evidence = CalibrationRunJson.markIncomplete(JsonObject(CalibrationRunJson.setsEvidence(listOf(rec(SetStatus.OK), rec(SetStatus.OK))) + ("errorCode" to JsonPrimitive(4)))),
        )
        val o = CalibrationRunOutcome.of(manifest("darkNoise" to ok(rec(SetStatus.OK)), "darkLadder" to err), dark)
        assertEquals("does_not_work: camera device error (2 sets; unfinished: Continue retries it)", o.steps.toMap()["darkLadder"])
        assertTrue("Continue" in o.headline, o.headline)
    }

    @Test
    fun outOfRangeSetsAreListed() {
        val r = TestResult(
            Verdict.INCONCLUSIVE, reason = "set statuses: ...",
            evidence = CalibrationRunJson.setsEvidence(listOf(rec(SetStatus.OK), rec(SetStatus.OUT_OF_RANGE, "centre level 0.900, target 0.40"))),
        )
        val o = CalibrationRunOutcome.of(manifest("darkNoise" to ok(), "darkLadder" to r), dark)
        val line = o.steps.toMap().getValue("darkLadder")
        assertTrue(line.startsWith("inconclusive"), line)
        assertTrue("ladder ISO 1600 2000 ms outOfRange: centre level 0.900, target 0.40" in line, line)
        assertFalse("Continue" in o.headline, o.headline)
    }
}

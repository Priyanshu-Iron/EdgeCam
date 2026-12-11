package com.edgecam.camera.calibration

import android.util.Log
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.camera.probe.tests.TagRecorder
import com.edgecam.core.BurstStore
import com.edgecam.core.InsufficientSpaceException
import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import com.edgecam.core.calibration.CalibrationPlan
import com.edgecam.core.calibration.CalibrationRunStore
import com.edgecam.core.calibration.CalibrationSetRecord
import com.edgecam.core.calibration.PlannedSet
import com.edgecam.core.calibration.SetKind
import com.edgecam.core.probe.ProbeTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Spec 5.1: lens covered, dark check, then per ISO in range 4 frames at 10 ms, saved as bursts in the run.
 * [isoOverride] (tests) replaces the planned ISOs; [burstStore] is where free space is checked; [darkCheck] false
 * (tests) skips the darkness check.
 */
class DarkNoiseStep(
    private val env: ProbeEnvironment,
    private val run: CalibrationRunStore,
    private val isoOverride: List<Int>? = null,
    private val burstStore: BurstStore = BurstStore(run.burstsDir),
    private val darkCheck: Boolean = true,
) : ProbeTest {
    override val name = CalibrationSteps.DARK_NOISE
    override val timeoutMs = STEP_FLOOR_TIMEOUT_MS

    private fun plan(facts: StepFacts): List<PlannedSet> = restrictIsos(
        CalibrationPlan.darkSession(facts.isoMin, facts.isoMax, facts.standardMaxNs, facts.longExposure.longestWorkingNs, facts.longExposure.vendorRouteE)
            .filter { it.kind == SetKind.DARK },
        isoOverride,
    )

    override fun timeoutMs(cameraId: String): Long = plannedTimeoutMs(env, cameraId) { plan(it) }

    override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
        val facts = stepFacts(env, cameraId)
        return runDarkSets(env, run, name, cameraId, facts, plan(facts), burstStore, darkCheck, awaitSetup)
    }
}

internal const val STEP_FLOOR_TIMEOUT_MS = 600_000L

/** The step's planned timeout ([stepTimeoutMs] over its sets), or the floor when the camera cannot be read. */
internal fun plannedTimeoutMs(env: ProbeEnvironment, cameraId: String, plan: (StepFacts) -> List<PlannedSet>): Long = try {
    val facts = stepFacts(env, cameraId)
    stepTimeoutMs(plan(facts).map { setFrameTimeNs(it.exposureNs ?: facts.longExposure.longestWorkingNs, facts.standardMaxNs) to it.frames })
} catch (e: Exception) {
    Log.w("EdgeCam", "calibration: no plan for the timeout, using $STEP_FLOOR_TIMEOUT_MS ms", e)
    STEP_FLOOR_TIMEOUT_MS
}

/** Tag acceptance over a step's configuration E captures; empty when none set a tag. */
internal fun tagEvidence(recorder: TagRecorder): Map<String, JsonElement> =
    if (recorder.accepted.isEmpty() && recorder.rejected.isEmpty()) {
        emptyMap()
    } else {
        mapOf(
            "tagsAccepted" to JsonArray(recorder.accepted.map { JsonPrimitive(it) }),
            "tagsRejected" to JsonArray(recorder.rejected.map { JsonPrimitive(it) }),
        )
    }

/**
 * The dark flows (spec 5.1, 5.2): free space for every set still to capture before anything else, the setup prompt,
 * the dark check at the highest planned ISO, then every set in order through [runPlannedSets] (progress saved to [run]
 * after each set; a retry of an incomplete step reuses its usable sets). Not dark after the re-prompt: inconclusive,
 * nothing captured (incomplete when an earlier attempt's sets are kept).
 */
internal suspend fun runDarkSets(
    env: ProbeEnvironment,
    run: CalibrationRunStore,
    stepName: String,
    cameraId: String,
    facts: StepFacts,
    sets: List<PlannedSet>,
    burstStore: BurstStore,
    darkCheck: Boolean,
    awaitSetup: suspend (String) -> Unit,
    extra: Map<String, JsonElement> = emptyMap(),
): TestResult {
    val reused = reusableSets(sets, run.incompleteSets(stepName))
    val todo = sets.filterIndexed { i, _ -> i !in reused }
    val kept = reused.toSortedMap().values.toList()
    try {
        burstStore.requireSpace(todo.sumOf { it.frames }, facts.bytesPerFrame)
    } catch (e: InsufficientSpaceException) {
        return facts.refusal(e, kept, extra)
    }
    val evidence = LinkedHashMap(extra)
    if (todo.isNotEmpty()) {
        awaitSetup(DARK_INSTRUCTION)
        if (darkCheck) {
            val (dn, dark) = darkCheck(env, cameraId, todo.maxOf { it.iso }, awaitSetup)
            evidence["darkSignalDn"] = JsonPrimitive(dn)
            if (!dark) {
                return if (kept.isEmpty()) {
                    TestResult(Verdict.INCONCLUSIVE, reason = REASON_NOT_DARK, evidence = facts.evidence(kept, evidence))
                } else {
                    facts.interrupted(Verdict.INCONCLUSIVE, REASON_NOT_DARK, kept, evidence)
                }
            }
        }
    }
    val recorder = TagRecorder()
    return runPlannedSets(facts, sets, reused, extra = { evidence + tagEvidence(recorder) }, progress = { run.saveProgress(cameraId, stepName, it) }) { set ->
        captureSet(env, cameraId, set, checkNotNull(set.exposureNs), facts.standardMaxNs, recorder = recorder)
    }
}

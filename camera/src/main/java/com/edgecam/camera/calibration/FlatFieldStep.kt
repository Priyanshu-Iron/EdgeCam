package com.edgecam.camera.calibration

import android.util.Log
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.camera.probe.tests.PatchMeter
import com.edgecam.camera.probe.tests.TagRecorder
import com.edgecam.core.BurstStore
import com.edgecam.core.InsufficientSpaceException
import com.edgecam.core.TestResult
import com.edgecam.core.calibration.CalibrationPlan
import com.edgecam.core.calibration.CalibrationRunStore
import com.edgecam.core.calibration.CalibrationSetRecord
import com.edgecam.core.calibration.ExposureSolver
import com.edgecam.core.calibration.PlannedSet
import com.edgecam.core.calibration.SetStatus
import com.edgecam.core.probe.ProbeTest
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonPrimitive

/**
 * Spec 5.3: for each ISO and each level in (0.15, 0.40, 0.75), meter one frame (the previous level's exposure scaled,
 * or 10 ms), solve the exposure, clamp it to the camera's minimum and the longest working exposure (configuration E
 * above the standard maximum), capture 4 frames and re-meter the first saved frame's centre patch. Outside
 * [0.6, 1.4] x target the set is captured once more at the corrected exposure ([settleFlat]), then kept as outOfRange.
 * Progress is saved to the run after each set; a retry of an incomplete step reuses its usable sets. Too bright at
 * the shortest exposure for 0.15 at the highest ISO prompts once. [isoOverride] and [burstStore] as in [DarkNoiseStep].
 */
class FlatFieldStep(
    private val env: ProbeEnvironment,
    private val run: CalibrationRunStore,
    private val isoOverride: List<Int>? = null,
    private val burstStore: BurstStore = BurstStore(run.burstsDir),
) : ProbeTest {
    override val name = CalibrationSteps.FLAT_FIELD
    override val timeoutMs = STEP_FLOOR_TIMEOUT_MS

    private fun plan(facts: StepFacts): List<PlannedSet> =
        restrictIsos(CalibrationPlan.flatSession(facts.isoMin, facts.isoMax), isoOverride)

    /** Exposures are metered, so the budget assumes every set at the longest working exposure. */
    override fun timeoutMs(cameraId: String): Long = plannedTimeoutMs(env, cameraId) { plan(it) }

    /** One metering frame: its exposure, centre level as a fraction of range, and whether a plane is near white. */
    private class Metering(val exposureNs: Long, val fraction: Double, val saturated: Boolean)

    override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
        val facts = stepFacts(env, cameraId)
        val sets = plan(facts)
        val prior = reusableSets(sets, run.incompleteSets(name))
        val kept = prior.toSortedMap().values.toList()
        try {
            burstStore.requireSpace(sets.filterIndexed { i, _ -> i !in prior }.sumOf { it.frames }, facts.bytesPerFrame)
        } catch (e: InsufficientSpaceException) {
            return facts.refusal(e, kept)
        }
        if (prior.size == sets.size) return facts.result(kept)
        awaitSetup(INSTRUCTION)
        val minNs = facts.minExposureNs
        val maxNs = if (facts.longExposure.vendorRouteE) facts.longExposure.longestWorkingNs else minOf(facts.longExposure.longestWorkingNs, facts.standardMaxNs)
        val meter = PatchMeter(env, cameraId)
        val recorder = TagRecorder()
        val highestIso = sets.maxOfOrNull { it.iso }
        var tooBrightPrompted = false

        suspend fun meterAt(exposureNs: Long, iso: Int): Metering {
            val r = meter.read(exposureNs, iso, 1, meterConfigure(exposureNs, iso, facts.standardMaxNs, recorder)).single()
            val black = r.blackLevels.average()
            val saturated = r.planeMeans.indices.any { (r.planeMeans[it] - r.blackLevels[it]) / (r.whiteLevel - r.blackLevels[it]) >= SATURATED }
            return Metering(exposureNs, fractionOfRange(meter.signal(r), black, r.whiteLevel), saturated)
        }

        /** Meters at [start], stepping down by 8x while a plane is near white and the minimum is not reached. */
        suspend fun meterUnsaturated(start: Long, iso: Int): Metering {
            var m = meterAt(start, iso)
            var tries = 0
            while (m.saturated && m.exposureNs > minNs && tries < MAX_STEP_DOWNS) {
                m = meterAt((m.exposureNs / STEP_DOWN).coerceAtLeast(minNs), iso)
                tries++
            }
            return m
        }

        var previous: Pair<Long, Double>? = null // exposure and the level it gave, same ISO
        var previousIso: Int? = null
        return runPlannedSets(
            facts, sets, prior,
            extra = { mapOf("tooBrightPrompted" to JsonPrimitive(tooBrightPrompted)) + tagEvidence(recorder) },
            progress = { run.saveProgress(cameraId, name, it) },
        ) { set ->
            if (set.iso != previousIso) previous = null
            previousIso = set.iso
            val level = checkNotNull(set.targetFraction) { "flat set without target level" }
            val start = (previous?.let { (ns, got) -> (ns * level / got).roundToLong() } ?: START_NS).coerceIn(minNs, maxNs)
            var m = meterUnsaturated(start, set.iso)
            if (!tooBrightPrompted && set.iso == highestIso && level == CalibrationPlan.FLAT_LEVELS.first() &&
                tooBright(m, level, minNs)
            ) {
                tooBrightPrompted = true
                awaitSetup("Too bright at ISO ${set.iso}. Lower the screen brightness or add a sheet of paper.")
                m = meterUnsaturated(start, set.iso)
            }
            val exposure = if (m.saturated) minNs else ExposureSolver.exposureFor(level, m.fraction, m.exposureNs, minNs, maxNs) ?: maxNs
            val predicted = m.fraction * exposure / m.exposureNs
            val first = captureSet(env, cameraId, set, exposure, facts.standardMaxNs, predicted, meterFirstFrame = true, recorder = recorder)
            val record = settleFlat(first, level, minNs, maxNs, recapture = { ns, guess ->
                captureSet(env, cameraId, set, ns, facts.standardMaxNs, guess, meterFirstFrame = true, recorder = recorder)
            }) { folder -> File(run.burstsDir, folder).deleteRecursively() }
            val measured = record.measuredFraction
            previous = if (measured != null && measured > 0 && measured.isFinite()) record.exposureNs to measured else previous
            Log.i(TAG, "flatField ISO ${set.iso} level $level: metered ${m.fraction} at ${m.exposureNs} ns, captured $record")
            record
        }
    }

    /** At the shortest exposure the level would still be above 1.4 x target (or a plane is still near white). */
    private fun tooBright(m: Metering, level: Double, minNs: Long): Boolean =
        m.saturated || m.fraction * minNs / m.exposureNs > level * (1 + ExposureSolver.TOLERANCE)

    private companion object {
        const val TAG = "EdgeCam"
        const val INSTRUCTION = "Open a blank white page on a laptop screen at full brightness. Lay two sheets of white paper " +
            "on the screen and hold the phone's camera flat against the paper. Keep it there until asked."
        const val START_NS = 10_000_000L
        const val SATURATED = 0.9
        const val STEP_DOWN = 8
        const val MAX_STEP_DOWNS = 4
    }
}

/**
 * Spec 5.3: a usable set whose re-metered level is outside tolerance is captured once more at the corrected exposure.
 * The first folder is deleted (with [delete]) only once the recapture is saved and usable; the recapture is then kept,
 * as outOfRange when still outside tolerance. A recapture that is unusable or throws leaves the first set, kept as
 * outOfRange with its measured level (an unusable recapture's folder is deleted). Unmetered or usable-in-range sets
 * are returned as they are.
 */
internal suspend fun settleFlat(
    first: CalibrationSetRecord,
    level: Double,
    minNs: Long,
    maxNs: Long,
    recapture: suspend (exposureNs: Long, predicted: Double) -> CalibrationSetRecord,
    delete: (folder: String) -> Unit,
): CalibrationSetRecord {
    fun usable(r: CalibrationSetRecord) = r.status == SetStatus.OK || r.status == SetStatus.PARTIAL
    fun outOfRange(r: CalibrationSetRecord, measured: Double, note: String? = null) = r.copy(
        status = SetStatus.OUT_OF_RANGE,
        reason = "centre level %.3f, target %.2f".format(measured, level) + (note?.let { "; $it" } ?: ""),
    )
    val measured = first.measuredFraction ?: return first
    if (!usable(first) || ExposureSolver.withinTolerance(level, measured)) return first
    val corrected = ExposureSolver.exposureFor(level, measured, first.exposureNs, minNs, maxNs)
    if (corrected == null || corrected == first.exposureNs) return outOfRange(first, measured)
    val second = try {
        recapture(corrected, measured * corrected / first.exposureNs)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return outOfRange(first, measured, "recapture failed: ${e.message ?: e::class.simpleName}")
    }
    if (!usable(second)) {
        second.folder?.let(delete)
        return outOfRange(first, measured, "recapture ${second.reason ?: "not usable"}")
    }
    first.folder?.let(delete)
    val now = second.measuredFraction
    return if (now != null && !ExposureSolver.withinTolerance(level, now)) outOfRange(second, now) else second
}

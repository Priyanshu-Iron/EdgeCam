package com.edgecam.camera.calibration

import com.edgecam.core.InsufficientSpaceException
import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import com.edgecam.core.calibration.CalibrationRunJson
import com.edgecam.core.calibration.CalibrationSetRecord
import com.edgecam.core.calibration.PlannedSet
import com.edgecam.core.calibration.SetStatus
import com.edgecam.core.probe.ProbeFailure
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Usable sets ([prior], from an incomplete earlier attempt of the step) that a retry keeps instead of capturing again,
 * keyed by their index in [planned]. A record matches a planned set with the same kind, ISO, level and hot pixel mode,
 * and the same exposure when the plan fixes one (flat exposures are metered). Each record is used once.
 */
internal fun reusableSets(planned: List<PlannedSet>, prior: List<CalibrationSetRecord>): Map<Int, CalibrationSetRecord> {
    val left = prior.filter { it.status == SetStatus.OK || it.status == SetStatus.PARTIAL }.toMutableList()
    val out = LinkedHashMap<Int, CalibrationSetRecord>()
    planned.forEachIndexed { i, set ->
        val hit = left.firstOrNull {
            it.kind == set.kind && it.iso == set.iso && it.targetFraction == set.targetFraction &&
                it.hotPixelMode == set.hotPixelMode && (set.exposureNs == null || it.exposureNs == set.exposureNs)
        }
        if (hit != null) {
            out[i] = hit
            left.remove(hit)
        }
    }
    return out
}

/**
 * Runs [planned] in order: a set in [reused] is kept as is, any other is captured with [capture]. After each capture
 * the sets so far (and the reused ones not reached yet) go to [progress] so a timeout or a kill keeps them. A storage
 * refusal, a camera error ([ProbeFailure]) or any other exception ends the step with every set kept and the result
 * marked incomplete, so Continue retries it; cancellation propagates. Otherwise the step's verdict over all its sets.
 */
internal suspend fun runPlannedSets(
    facts: StepFacts,
    planned: List<PlannedSet>,
    reused: Map<Int, CalibrationSetRecord>,
    extra: () -> Map<String, JsonElement> = { emptyMap() },
    progress: (JsonObject) -> Unit,
    capture: suspend (PlannedSet) -> CalibrationSetRecord,
): TestResult {
    val records = mutableListOf<CalibrationSetRecord>()
    var next = 0
    fun kept() = records + reused.filterKeys { it >= next }.toSortedMap().values
    try {
        while (next < planned.size) {
            val i = next
            val r = reused[i]
            if (r != null) {
                records += r
                next++
                continue
            }
            records += capture(planned[i])
            next++
            progress(facts.evidence(kept(), extra()))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: InsufficientSpaceException) {
        return facts.refusal(e, kept(), extra())
    } catch (e: ProbeFailure) {
        return facts.interrupted(Verdict.DOES_NOT_WORK, e.message, kept(), extra() + ("errorCode" to (e.code?.let { JsonPrimitive(it) } ?: JsonNull)))
    } catch (e: Exception) {
        return facts.interrupted(Verdict.INCONCLUSIVE, "${e::class.simpleName}: ${e.message}", kept(), extra())
    }
    return facts.result(records, extra())
}

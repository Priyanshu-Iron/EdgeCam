package com.edgecam.core.calibration

import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * What the Calibrate tab shows when a run stops: a headline and one line per flow with its verdict, reason, set count,
 * every set that is not ok or partial, and the storage numbers of a refusal (spec 8: verdicts visible, as on the Probe tab).
 */
data class CalibrationRunOutcome(val headline: String, val steps: List<Pair<String, String>>, val allWorked: Boolean) {
    companion object {
        private val wire = Json { encodeDefaults = true }
        private const val MB = 1_000_000L

        private fun name(v: Verdict) = wire.encodeToJsonElement(Verdict.serializer(), v).jsonPrimitive.content
        private fun name(k: SetKind) = wire.encodeToJsonElement(SetKind.serializer(), k).jsonPrimitive.content
        private fun name(s: SetStatus) = wire.encodeToJsonElement(SetStatus.serializer(), s).jsonPrimitive.content

        fun of(m: CalibrationRunManifest, flows: List<String>): CalibrationRunOutcome {
            val lines = flows.map { flow -> flow to (m.steps[flow]?.let { line(it) } ?: "not run") }
            val unfinished = flows.any { f -> m.steps[f]?.let { CalibrationRunJson.isComplete(it) } != true }
            val allWorked = !unfinished && flows.all { m.steps[it]?.verdict == Verdict.WORKS }
            val headline = when {
                allWorked -> "Run ${m.runId} saved. Pull it with tools/pull.sh --calibration-runs."
                unfinished -> "Run ${m.runId} saved with problems; Continue retries the unfinished flows."
                else -> "Run ${m.runId} saved with problems. Pull it with tools/pull.sh --calibration-runs."
            }
            return CalibrationRunOutcome(headline, lines, allWorked)
        }

        private fun line(r: TestResult): String {
            val sets = CalibrationRunJson.sets(r)
            val parts = mutableListOf("${sets.size} set${if (sets.size == 1) "" else "s"}")
            if (!CalibrationRunJson.isComplete(r)) parts += "unfinished: Continue retries it"
            val needed = (r.evidence["neededBytes"] as? JsonPrimitive)?.longOrNull
            val available = (r.evidence["availableBytes"] as? JsonPrimitive)?.longOrNull
            if (needed != null && available != null) parts += "needs ${needed / MB} MB, ${available / MB} MB free"
            val bad = sets.filter { it.status != SetStatus.OK && it.status != SetStatus.PARTIAL }.map {
                "${name(it.kind)} ISO ${it.iso} ${it.exposureNs / 1_000_000} ms ${name(it.status)}" + (it.reason?.let { why -> ": $why" } ?: "")
            }
            val head = name(r.verdict) + (if (r.verdict != Verdict.WORKS && r.reason != null && bad.isEmpty()) ": ${r.reason}" else "")
            return "$head (${parts.joinToString("; ")})" + if (bad.isEmpty()) "" else "; " + bad.joinToString("; ")
        }
    }
}

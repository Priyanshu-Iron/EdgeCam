package com.edgecam.camera.probe.tests

import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import com.edgecam.core.probe.ProbeFailure
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Pure decisions and evidence of the full-resolution RAW probe (spec 4.2); the camera work is in [FullResRawTest]. */
internal data class PixelSize(val width: Int, val height: Int) {
    val area: Long get() = width.toLong() * height
    override fun toString() = "${width}x$height"
}

/** A flat `[w, h, w, h, ...]` list (the `availableRawSizes` layout) as sizes; a trailing odd value and non-positive pairs are dropped. */
internal fun sizesFromFlatList(values: List<Int>): List<PixelSize> =
    values.chunked(2).filter { it.size == 2 && it[0] > 0 && it[1] > 0 }.map { PixelSize(it[0], it[1]) }

/** The largest listed size with more pixels than [largestAdvertised]; null when there is none. */
internal fun fullResCandidate(listed: List<PixelSize>, largestAdvertised: PixelSize?): PixelSize? =
    listed.filter { largestAdvertised == null || it.area > largestAdvertised.area }.maxByOrNull { it.area }

internal const val ATTEMPT_STANDARD_MAX_RES = "standardMaxRes"
internal const val ATTEMPT_PLAIN_RAW16 = "plainRaw16"
internal const val ATTEMPT_PLAIN_RAW10 = "plainRaw10"
internal const val ATTEMPT_MOT_RAW16 = "motRaw16"

/** The attempts in order; the standard maximum-resolution route only when its stream configuration map lists a RAW format. */
internal fun attemptNames(maxResMapListsRaw: Boolean): List<String> =
    listOfNotNull(ATTEMPT_STANDARD_MAX_RES.takeIf { maxResMapListsRaw }, ATTEMPT_PLAIN_RAW16, ATTEMPT_PLAIN_RAW10, ATTEMPT_MOT_RAW16)

internal data class AttemptOutcome(val works: Boolean, val errorCode: Int?, val reason: String?)

/** How an exception reads in the attempts log: a ProbeFailure (camera error) by its message, anything else with its class. */
internal fun failureDescription(e: Exception): String =
    if (e is ProbeFailure) e.message.orEmpty() else "${e.javaClass.simpleName}: ${e.message}"

/** [block]'s outcome, or a failed attempt recording any exception (with a camera error code if it has one). Cancellation propagates. */
internal inline fun attemptCatching(block: () -> AttemptOutcome): AttemptOutcome = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    AttemptOutcome(false, (e as? ProbeFailure)?.code, failureDescription(e))
}

/** [block]'s value with no failure, or no value and the failure's description. Cancellation propagates. */
internal inline fun <T : Any> failureCatching(block: () -> T): Pair<T?, String?> = try {
    block() to null
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null to failureDescription(e)
}

internal data class AttemptRecord(val name: String, val works: Boolean, val errorCode: Int?, val reason: String?)

internal class AttemptLog(val records: List<AttemptRecord>) {
    val workingAttempt: String? get() = records.firstOrNull { it.works }?.name
}

/** Runs [attempt] for each name in order and stops after the first that works. A failed attempt always carries a reason. */
internal suspend fun runAttempts(names: List<String>, attempt: suspend (String) -> AttemptOutcome): AttemptLog {
    val records = mutableListOf<AttemptRecord>()
    for (name in names) {
        val outcome = attempt(name)
        records += AttemptRecord(
            name,
            outcome.works,
            outcome.errorCode,
            if (outcome.works) null else outcome.reason ?: "no frame of the candidate size arrived",
        )
        if (outcome.works) break
    }
    return AttemptLog(records)
}

internal data class BurstFolders(val fullRes: String, val binned: String)

/**
 * The `fullResRaw` result. No candidate: does_not_work. Some attempt worked: works with the burst folders, or
 * inconclusive with [captureFailure] when the full-resolution or binned bursts could not then be captured.
 * No attempt worked: does_not_work.
 */
internal fun fullResResult(candidate: PixelSize?, log: AttemptLog, bursts: BurstFolders?, captureFailure: String?): TestResult {
    val working = log.workingAttempt
    val evidence = JsonObject(
        mapOf(
            "candidateSize" to (candidate?.let { JsonPrimitive(it.toString()) } ?: JsonNull),
            "attempts" to JsonArray(
                log.records.map {
                    JsonObject(
                        mapOf(
                            "name" to JsonPrimitive(it.name),
                            "verdict" to JsonPrimitive(verdictName(if (it.works) Verdict.WORKS else Verdict.DOES_NOT_WORK)),
                            "errorCode" to (it.errorCode?.let { code -> JsonPrimitive(code) } ?: JsonNull),
                            "reason" to (it.reason?.let { reason -> JsonPrimitive(reason) } ?: JsonNull),
                        ),
                    )
                },
            ),
            "workingAttempt" to (working?.let { JsonPrimitive(it) } ?: JsonNull),
            "fullResBurst" to (bursts?.let { JsonPrimitive(it.fullRes) } ?: JsonNull),
            "binnedBurst" to (bursts?.let { JsonPrimitive(it.binned) } ?: JsonNull),
        ),
    )
    return when {
        candidate == null -> TestResult(Verdict.DOES_NOT_WORK, reason = "no larger RAW size listed", evidence = evidence)
        working == null -> TestResult(Verdict.DOES_NOT_WORK, reason = "no attempt delivered a $candidate frame", evidence = evidence)
        bursts == null -> TestResult(
            Verdict.INCONCLUSIVE,
            reason = "$working delivered a $candidate frame, but the bursts failed: ${captureFailure ?: "unknown"}",
            evidence = evidence,
        )
        else -> TestResult(Verdict.WORKS, reason = "$working delivered a $candidate frame", evidence = evidence)
    }
}

/** The `fullResRawDetail` result saved when the stream works; the PC decides whether the detail is real. */
internal fun fullResDetailResult(bursts: BurstFolders): TestResult = TestResult(
    Verdict.INCONCLUSIVE,
    reason = AWAITING_PC_ANALYSIS,
    evidence = JsonObject(
        mapOf<String, JsonElement>("fullResBurst" to JsonPrimitive(bursts.fullRes), "binnedBurst" to JsonPrimitive(bursts.binned)),
    ),
)

internal const val AWAITING_PC_ANALYSIS = "awaiting PC analysis"

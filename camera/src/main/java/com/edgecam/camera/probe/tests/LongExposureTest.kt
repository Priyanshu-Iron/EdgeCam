package com.edgecam.camera.probe.tests

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Log
import android.util.Range
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.VendorTagInfo
import com.edgecam.camera.VendorTags
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import com.edgecam.core.probe.ProbeFailure
import com.edgecam.core.probe.ProbeTest
import com.edgecam.core.verdicts.ExposureStep
import com.edgecam.core.verdicts.LongExposureVerdict
import com.edgecam.core.verdicts.StepOutcome
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Whether exposures longer than the advertised maximum really reach the sensor, judged from RAW signal (spec 4.1).
 * A ladder of doubling exposures runs under configurations A to D; each step is compared with a half-length
 * reference at the same ISO, and a configuration's ladder stops at its first step that does not work.
 */
class LongExposureTest(private val env: ProbeEnvironment) : ProbeTest {
    override val name = ProbeTestNames.LONG_EXPOSURE
    override val timeoutMs = 1_200_000L

    /** [tags] gives the vendor tags for a capture at the given exposure. */
    private class Configuration(val name: String, val tags: (exposureNs: Long) -> List<TagSetting<*>>)

    private class StepRecord(val outcome: StepOutcome, val evidence: JsonObject)

    /** [keysRejected]: a tag was rejected, so the configuration was not run and [evidence] says it was skipped. */
    private class Ladder(val evidence: JsonObject, val firstStep: StepOutcome?, val maxWorkingExposureNs: Long, val keysRejected: Boolean)

    override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
        awaitSetup(INSTRUCTION)
        val characteristics = env.dumper.characteristics(cameraId)
        val base = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)) { "no exposure range" }.upper
        val isoRange = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)) { "no ISO range" }
        val top = VendorTags.characteristic(characteristics, VendorTags.MOTO_EXPOSURE_RANGE, LongArray::class.java)
            ?.getOrNull(1) ?: DEFAULT_TOP_NS
        val ladder = generateSequence(base * 2) { it * 2 }.takeWhile { it <= top }.toList()
        val catalog = VendorTags.catalog(env.context)
        Log.i(TAG, "longExposure on camera $cameraId: base $base ns, ladder $ladder, ISO $isoRange")

        val motCamera2 = TagSetting(VendorTags.MOTO_IS_MOTCAMERA2, Byte::class.javaObjectType, 1.toByte())
        val priority = { exposureNs: Long ->
            listOf(
                TagSetting(VendorTags.QTI_SELECT_PRIORITY, Int::class.javaObjectType, EXPOSURE_PRIORITY),
                TagSetting(VendorTags.QTI_USE_ISO_EXP_PRIORITY, Long::class.javaObjectType, exposureNs),
            )
        }
        val configurations = listOf(
            Configuration("A") { emptyList() },
            Configuration("B") { listOf(motCamera2) },
            Configuration("C") { priority(it) },
            Configuration("D") { listOf(motCamera2) + priority(it) },
        )

        val evidence = linkedMapOf<String, JsonElement>()
        val ran = linkedMapOf<String, Ladder>()
        val keysMissing = mutableSetOf<String>()
        for (configuration in configurations) {
            val reachedTop = ladder.isNotEmpty() && ran.values.any { it.maxWorkingExposureNs == ladder.last() }
            val skipped = when {
                reachedTop -> "not needed"
                configuration.name == "D" && ("B" in keysMissing || "C" in keysMissing) -> KEY_NOT_AVAILABLE
                else -> null
            }
            if (skipped != null) {
                evidence[configuration.name] = JsonObject(mapOf("skipped" to JsonPrimitive(skipped)))
                continue
            }
            val result = runLadder(PatchMeter(env, cameraId), configuration, base, ladder, isoRange, catalog)
            evidence[configuration.name] = result.evidence
            if (result.keysRejected) keysMissing += configuration.name else ran[configuration.name] = result
        }

        // Configuration A has no vendor tags, so it always runs and ran is never empty.
        val maxWorking = ran.values.maxOf { it.maxWorkingExposureNs }
        val best = ran.entries.first { it.value.maxWorkingExposureNs == maxWorking }.key
        evidence["maxWorkingExposureNs"] = JsonPrimitive(maxWorking)
        evidence["bestConfiguration"] = JsonPrimitive(best)
        val firstSteps = ran.values.map { it.firstStep }
        val (verdict, reason) = when {
            maxWorking > base -> Verdict.WORKS to "longest working exposure $maxWorking ns with configuration $best"
            ladder.isEmpty() -> Verdict.INCONCLUSIVE to "no ladder step between the advertised maximum and $top ns"
            firstSteps.all { it?.verdict == Verdict.INCONCLUSIVE } ->
                Verdict.INCONCLUSIVE to firstSteps.first()?.reason
            else -> Verdict.DOES_NOT_WORK to "no configuration exposed longer than the advertised $base ns"
        }
        Log.i(TAG, "longExposure verdict $verdict ($reason)")
        return TestResult(verdict, reason = reason, evidence = JsonObject(evidence))
    }

    /** Runs [ladder] in ascending order under [configuration], stopping after its first step that does not work. */
    private suspend fun runLadder(
        meter: PatchMeter,
        configuration: Configuration,
        base: Long,
        ladder: List<Long>,
        isoRange: Range<Int>,
        catalog: List<VendorTagInfo>,
    ): Ladder {
        val recorder = TagRecorder()
        val steps = mutableListOf<ExposureStep>()
        val records = mutableListOf<StepRecord>()
        var firstResult: TotalCaptureResult? = null
        for (t in ladder) {
            val record = try {
                measureStep(meter, configuration, recorder, t, isoRange, base, steps) { result ->
                    if (firstResult == null) firstResult = result
                }
            } catch (e: ProbeFailure) {
                failedStep(t, e)
            }
            if (record == null || recorder.rejected.isNotEmpty()) {
                Log.i(TAG, "longExposure ${configuration.name}: tags rejected ${recorder.rejected}")
                val skipped = JsonObject(
                    mapOf(
                        "skipped" to JsonPrimitive(KEY_NOT_AVAILABLE),
                        "tagsRejected" to JsonArray(recorder.rejected.map { JsonPrimitive(it) }),
                    ),
                )
                return Ladder(skipped, null, base, keysRejected = true)
            }
            records += record
            Log.i(TAG, "longExposure ${configuration.name} step $t ns: ${record.evidence}")
            if (record.outcome.verdict != Verdict.WORKS) break
        }
        val maxWorking = records.filter { it.outcome.verdict == Verdict.WORKS }.maxOfOrNull { it.outcome.requestedNs } ?: base
        val evidence = JsonObject(
            mapOf(
                "steps" to JsonArray(records.map { it.evidence }),
                "maxWorkingExposureNs" to JsonPrimitive(maxWorking),
            ) + recorder.evidence(firstResult, catalog),
        )
        return Ladder(evidence, records.firstOrNull()?.outcome, maxWorking, keysRejected = false)
    }

    /**
     * Meters one frame at t / 2 and minimum ISO, chooses the ISO that puts that frame near [TARGET_SIGNAL_DN], then
     * captures a reference frame at t / 2 and two frames at t at that ISO. [steps] holds the earlier working steps;
     * the new step is appended to it. Returns null, without capturing further, if a vendor tag was rejected.
     */
    private suspend fun measureStep(
        meter: PatchMeter,
        configuration: Configuration,
        recorder: TagRecorder,
        t: Long,
        isoRange: Range<Int>,
        base: Long,
        steps: MutableList<ExposureStep>,
        onFirstResult: (TotalCaptureResult) -> Unit,
    ): StepRecord? {
        val half = t / 2
        fun withTags(exposureNs: Long): CaptureSettings.() -> CaptureSettings = {
            copy(requestExtras = { builder -> recorder.apply(builder, configuration.tags(exposureNs)) })
        }
        val metering = meter.read(half, isoRange.lower, 1, withTags(half)).single()
        onFirstResult(metering.result)
        if (recorder.rejected.isNotEmpty()) return null
        val meteringSignal = meter.signal(metering)
        val iso = chooseIso(meteringSignal, isoRange)
        val reference = meter.read(half, iso, 1, withTags(half)).single()
        val frames = meter.read(t, iso, 2, withTags(t))
        val reportedNs = frames.maxBy { abs(it.reportedExposureNs - t) }.reportedExposureNs
        val step = ExposureStep(
            requestedNs = t,
            reportedNs = reportedNs,
            frameGapNs = frames[1].timestampNs - frames[0].timestampNs,
            signal = frames.sumOf { meter.signal(it) } / frames.size,
            referenceNs = half,
            referenceSignal = meter.signal(reference),
            patchMeanFractionOfWhite = frames.maxOf { it.planeMeans.max() / it.whiteLevel },
        )
        steps += step
        val outcome = LongExposureVerdict.evaluate(base, steps).steps.last()
        val evidence = stepEvidence(
            step, iso, outcome,
            "meteringSignal" to JsonPrimitive(meteringSignal),
            "referenceNs" to JsonPrimitive(half),
            "referenceReportedNs" to JsonPrimitive(reference.reportedExposureNs),
            "reportedNsPerFrame" to JsonArray(frames.map { JsonPrimitive(it.reportedExposureNs) }),
            "reportedIso" to JsonArray(frames.map { JsonPrimitive(it.result.get(CaptureResult.SENSOR_SENSITIVITY)) }),
            "reportedFrameDurationNs" to JsonArray(frames.map { JsonPrimitive(it.result.get(CaptureResult.SENSOR_FRAME_DURATION)) }),
            "patchMeanFractionOfWhite" to JsonPrimitive(step.patchMeanFractionOfWhite),
            "planeMeans" to JsonArray(frames.map { r -> JsonArray(r.planeMeans.map { JsonPrimitive(it) }) }),
            "referencePlaneMeans" to JsonArray(reference.planeMeans.map { JsonPrimitive(it) }),
            "blackLevels" to JsonArray(frames[0].blackLevels.map { JsonPrimitive(it) }),
            "whiteLevel" to JsonPrimitive(frames[0].whiteLevel),
        )
        return StepRecord(outcome, evidence)
    }

    /** A step whose capture failed: does_not_work, with the error code and message in its evidence. */
    private fun failedStep(t: Long, e: ProbeFailure): StepRecord {
        val outcome = StepOutcome(t, Verdict.DOES_NOT_WORK, REASON_CAPTURE_FAILED)
        val fields = mapOf(
            "requestedNs" to JsonPrimitive(t),
            "reportedNs" to JsonNull,
            "frameGapNs" to JsonNull,
            "signal" to JsonNull,
            "referenceSignal" to JsonNull,
            "iso" to JsonNull,
            "verdict" to JsonPrimitive(verdictName(outcome.verdict)),
            "reason" to JsonPrimitive(REASON_CAPTURE_FAILED),
            "errorCode" to (e.code?.let { JsonPrimitive(it) } ?: JsonNull),
            "error" to JsonPrimitive(e.message),
        )
        return StepRecord(outcome, JsonObject(fields))
    }

    private fun stepEvidence(step: ExposureStep, iso: Int, outcome: StepOutcome, vararg extra: Pair<String, JsonElement>) =
        JsonObject(
            mapOf(
                "requestedNs" to JsonPrimitive(step.requestedNs),
                "reportedNs" to JsonPrimitive(step.reportedNs),
                "frameGapNs" to JsonPrimitive(step.frameGapNs),
                "signal" to JsonPrimitive(step.signal),
                "referenceSignal" to JsonPrimitive(step.referenceSignal),
                "iso" to JsonPrimitive(iso),
                "verdict" to JsonPrimitive(verdictName(outcome.verdict)),
                "reason" to (outcome.reason?.let { JsonPrimitive(it) } ?: JsonNull),
            ) + extra,
        )

    private companion object {
        const val TAG = "EdgeCam"
        const val INSTRUCTION =
            "Rest the phone so it cannot move, pointed at a dim, evenly lit wall. Do not touch it until this test finishes."
        const val DEFAULT_TOP_NS = 32_000_000_000L
        const val TARGET_SIGNAL_DN = 100.0
        const val EXPOSURE_PRIORITY = 1
        const val KEY_NOT_AVAILABLE = "key not available"
        const val REASON_CAPTURE_FAILED = "capture failed"

        /** clamp(round(minIso x 100 / signal), minIso, maxIso); a signal at or below zero gets the maximum ISO. */
        fun chooseIso(signal: Double, isoRange: Range<Int>): Int {
            if (!(signal > 0.0)) return isoRange.upper
            val iso = (isoRange.lower * TARGET_SIGNAL_DN / signal).roundToLong()
            return iso.coerceIn(isoRange.lower.toLong(), isoRange.upper.toLong()).toInt()
        }
    }
}

internal fun verdictName(verdict: Verdict) = when (verdict) {
    Verdict.WORKS -> "works"
    Verdict.DOES_NOT_WORK -> "does_not_work"
    Verdict.INCONCLUSIVE -> "inconclusive"
}

/** One vendor tag set by name with [VendorTags.trySet]. */
internal class TagSetting<T>(val name: String, private val type: Class<T>, private val value: T) {
    fun applyTo(builder: CaptureRequest.Builder): Boolean = VendorTags.trySet(builder, name, type, value)
}

/** Applies vendor tags to request builders and remembers, per name, whether every attempt was accepted. */
internal class TagRecorder {
    private val outcomes = ConcurrentHashMap<String, Boolean>()

    val accepted: List<String> get() = outcomes.filterValues { it }.keys.sorted()
    val rejected: List<String> get() = outcomes.filterValues { !it }.keys.sorted()

    fun apply(builder: CaptureRequest.Builder, tags: List<TagSetting<*>>) {
        tags.forEach { tag -> outcomes.merge(tag.name, tag.applyTo(builder)) { a, b -> a && b } }
    }

    /** "tagsAccepted", and "tagsEchoed": for each accepted name, whether [result] returned it by name, and its value. */
    fun evidence(result: CaptureResult?, catalog: List<VendorTagInfo>): Map<String, JsonElement> {
        val names = accepted
        val echoed = result?.let { r ->
            VendorTags.resultTagsByName(r, catalog.filter { it.name in names }, ECHO_PREFIXES)
        }.orEmpty()
        return mapOf(
            "tagsAccepted" to JsonArray(names.map { JsonPrimitive(it) }),
            "tagsEchoed" to JsonObject(
                names.associateWith { name ->
                    JsonObject(
                        mapOf(
                            "echoed" to JsonPrimitive(name in echoed),
                            "value" to (echoed[name]?.let { Json.parseToJsonElement(it) } ?: JsonNull),
                        ),
                    )
                },
            ),
        )
    }

    private companion object {
        val ECHO_PREFIXES = listOf("com.lenovo.moto.", "org.codeaurora.qcamera3.")
    }
}

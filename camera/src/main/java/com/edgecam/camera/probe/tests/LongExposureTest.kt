package com.edgecam.camera.probe.tests

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Log
import android.util.Range
import com.edgecam.camera.CameraFailure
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
 * A ladder of doubling exposures runs under configurations A to E; each step is compared with a half-length
 * reference at the same ISO, and a configuration's ladder stops at its first step that does not work.
 *
 * A to D use the standard manual keys (AE off, exposure, frame duration). E reproduces the stock camera's Pro-mode
 * request: AE on and locked, the template's exposure and frame duration, and the exposure and ISO in Motorola tags.
 */
class LongExposureTest(private val env: ProbeEnvironment) : ProbeTest {
    override val name = ProbeTestNames.LONG_EXPOSURE
    override val timeoutMs = 1_800_000L

    /**
     * [tags] gives the vendor tags for a capture at the given exposure and ISO. [stockProMode]: the standard exposure
     * controls are left to the template and the reported exposure is not checked.
     */
    private class Configuration(
        val name: String,
        val stockProMode: Boolean = false,
        val tags: (exposureNs: Long, iso: Int) -> List<TagSetting<*>>,
    )

    /** [shot] is null for a step that could not be measured. */
    private class StepRecord(val outcome: StepOutcome, val evidence: JsonObject, val shot: Shot? = null)

    /** [keysRejected]: a tag was rejected, so the configuration was not run and [evidence] says it was skipped. */
    private class Ladder(val evidence: JsonObject, val lastStep: StepOutcome?, val maxWorkingExposureNs: Long, val keysRejected: Boolean)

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

        val configurations = LONG_EXPOSURE_CONFIGURATIONS.map { configurationName ->
            Configuration(configurationName, stockProMode = configurationName == STOCK_PRO_CONFIGURATION) { t, iso ->
                longExposureTags(configurationName, t, iso)
            }
        }
        val meter = PatchMeter(env, cameraId)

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
            val anchor = if (configuration.stockProMode) configurations.first() else null
            val result = runLadder(meter, configuration, anchor, base, ladder, isoRange, catalog)
            evidence[configuration.name] = result.evidence
            if (result.keysRejected) keysMissing += configuration.name else ran[configuration.name] = result
        }

        // Configuration A has no vendor tags, so it always runs and ran is never empty.
        val overall = overallLongExposure(
            base, ladder, ran.map { (name, result) -> LadderSummary(name, result.maxWorkingExposureNs, result.lastStep) },
        )
        evidence["maxWorkingExposureNs"] = JsonPrimitive(overall.maxWorkingExposureNs)
        evidence["bestConfiguration"] = JsonPrimitive(overall.bestConfiguration)
        evidence["limitedByScene"] = JsonPrimitive(overall.limitedByScene)
        Log.i(TAG, "longExposure verdict ${overall.verdict} (${overall.reason}), limited by scene ${overall.limitedByScene}")
        return TestResult(overall.verdict, reason = overall.reason, evidence = JsonObject(evidence))
    }

    /** Capture settings that apply [configuration] for a capture at [exposureNs] and [iso], recording tag acceptance. */
    private fun settingsFor(
        configuration: Configuration,
        recorder: TagRecorder,
        exposureNs: Long,
        iso: Int,
    ): CaptureSettings.() -> CaptureSettings = longExposureSettings(configuration.name, recorder, exposureNs, iso)

    /**
     * Runs [ladder] in ascending order under [configuration], stopping after its first step that does not work.
     * With an [anchor] configuration, first shoots one frame at [base] through the anchor and one through
     * [configuration] at the same ISO number, as evidence of whether both mean the same exposure and ISO.
     */
    private suspend fun runLadder(
        meter: PatchMeter,
        configuration: Configuration,
        anchor: Configuration?,
        base: Long,
        ladder: List<Long>,
        isoRange: Range<Int>,
        catalog: List<VendorTagInfo>,
    ): Ladder {
        val recorder = TagRecorder()
        val steps = mutableListOf<ExposureStep>()
        val records = mutableListOf<StepRecord>()
        var firstResult: TotalCaptureResult? = null
        val onResult = { result: TotalCaptureResult -> if (firstResult == null) firstResult = result }
        val skipped = {
            Log.i(TAG, "longExposure ${configuration.name}: tags rejected ${recorder.rejected}")
            val evidence = JsonObject(
                mapOf(
                    "skipped" to JsonPrimitive(KEY_NOT_AVAILABLE),
                    "tagsRejected" to JsonArray(recorder.rejected.map { JsonPrimitive(it) }),
                ),
            )
            Ladder(evidence, null, base, keysRejected = true)
        }
        val anchorEvidence = anchor?.let { measureAnchor(meter, it, configuration, recorder, base, isoRange, onResult) }.orEmpty()
        if (recorder.rejected.isNotEmpty()) return skipped()
        for (t in ladder) {
            val record = try {
                measureStep(meter, configuration, recorder, t, isoRange, base, steps, onResult)
            } catch (e: CameraFailure) {
                failedStep(t, Verdict.DOES_NOT_WORK, REASON_CAPTURE_FAILED, e)
            } catch (e: ProbeFailure) {
                failedStep(t, Verdict.INCONCLUSIVE, e.message ?: REASON_MEASUREMENT_FAILED, e)
            }
            if (record == null || recorder.rejected.isNotEmpty()) return skipped()
            records += record
            Log.i(TAG, "longExposure ${configuration.name} step $t ns: ${record.evidence}")
            if (record.outcome.verdict != Verdict.WORKS) break
        }
        val maxWorking = records.filter { it.outcome.verdict == Verdict.WORKS }.maxOfOrNull { it.outcome.requestedNs } ?: base

        // Evidence only, after a scaling failure: the failing step again at the previous step's ISO, and every
        // remaining step judged on its own. Neither changes a verdict or maxWorkingExposureNs.
        var beyond: List<JsonObject>? = null
        val last = records.lastOrNull()
        if (last?.outcome?.reason == REASON_SIGNAL_NOT_SCALED && last.shot != null) {
            val previousIso = records.getOrNull(records.size - 2)?.shot?.iso
            val repeat = repeatAtIso(meter, configuration, recorder, last.outcome.requestedNs, last.shot, previousIso, base)
            records[records.lastIndex] = StepRecord(last.outcome, JsonObject(last.evidence + ("repeatAtPreviousIso" to repeat)), last.shot)
            beyond = ladder.filter { it > last.outcome.requestedNs }.map { t ->
                val entry = try {
                    measureStep(meter, configuration, recorder, t, isoRange, base, steps = null, onResult = {})?.evidence
                        ?: JsonObject(mapOf("requestedNs" to JsonPrimitive(t), "skipped" to JsonPrimitive(KEY_NOT_AVAILABLE)))
                } catch (e: CameraFailure) {
                    failedStep(t, Verdict.DOES_NOT_WORK, REASON_CAPTURE_FAILED, e).evidence
                } catch (e: ProbeFailure) {
                    failedStep(t, Verdict.INCONCLUSIVE, e.message ?: REASON_MEASUREMENT_FAILED, e).evidence
                }
                Log.i(TAG, "longExposure ${configuration.name} beyond first failure $t ns: $entry")
                entry
            }
        }
        val evidence = JsonObject(
            anchorEvidence + mapOf(
                "steps" to JsonArray(records.map { it.evidence }),
                "maxWorkingExposureNs" to JsonPrimitive(maxWorking),
            ) + (beyond?.let { mapOf("beyondFirstFailure" to JsonArray(it)) } ?: emptyMap()) +
                recorder.evidence(firstResult, catalog),
        )
        return Ladder(evidence, records.lastOrNull()?.outcome, maxWorking, keysRejected = false)
    }

    /**
     * The scaling-failed step [t] shot again at [previousIso] (bracketed reference, two long frames) and judged on its
     * own; `{"skipped": ...}` when there is no previous step or its long frames are predicted to pass 60% of white.
     */
    private suspend fun repeatAtIso(
        meter: PatchMeter,
        configuration: Configuration,
        recorder: TagRecorder,
        t: Long,
        failed: Shot,
        previousIso: Int?,
        base: Long,
    ): JsonElement {
        if (previousIso == null) return JsonObject(mapOf("skipped" to JsonPrimitive("no previous step")))
        val scale = previousIso.toDouble() / failed.iso
        val predicted = failed.frames.maxOf { frame ->
            frame.planeMeans.indices.maxOf { p -> frame.blackLevels[p] + (frame.planeMeans[p] - frame.blackLevels[p]) * scale } / frame.whiteLevel
        }
        if (predicted >= REPEAT_MAX_FRACTION) return JsonObject(mapOf("skipped" to JsonPrimitive("would saturate")))
        return try {
            judge(meter, configuration, shoot(meter, configuration, recorder, t, previousIso, meteringSignal = null), t, base, priorSteps = null).evidence
        } catch (e: CameraFailure) {
            failedStep(t, Verdict.DOES_NOT_WORK, REASON_CAPTURE_FAILED, e).evidence
        } catch (e: ProbeFailure) {
            failedStep(t, Verdict.INCONCLUSIVE, e.message ?: REASON_MEASUREMENT_FAILED, e).evidence
        }
    }

    /** Anchor evidence: signals at [base] through [anchor] and through [configuration] at one ISO, or the failure. */
    private suspend fun measureAnchor(
        meter: PatchMeter,
        anchor: Configuration,
        configuration: Configuration,
        recorder: TagRecorder,
        base: Long,
        isoRange: Range<Int>,
        onResult: (TotalCaptureResult) -> Unit,
    ): Map<String, JsonElement> = try {
        val anchorRecorder = TagRecorder()
        val metering = meter.signal(meter.read(base, isoRange.lower, 1, settingsFor(anchor, anchorRecorder, base, isoRange.lower)).single())
        val iso = chooseIso(metering, isoRange)
        val viaAnchor = meter.read(base, iso, 1, settingsFor(anchor, anchorRecorder, base, iso)).single()
        val viaConfiguration = meter.read(base, iso, 1, settingsFor(configuration, recorder, base, iso)).single()
        onResult(viaConfiguration.result)
        val signalA = meter.signal(viaAnchor)
        val signalE = meter.signal(viaConfiguration)
        val result = mapOf(
            "anchorExposureNs" to JsonPrimitive(base),
            "anchorIso" to JsonPrimitive(iso),
            "anchorSignalA" to JsonPrimitive(signalA),
            "anchorSignalE" to JsonPrimitive(signalE),
            "anchorRatio" to JsonPrimitive(signalE / signalA),
            "anchorReportedExposureNsE" to JsonPrimitive(viaConfiguration.reportedExposureNs),
            "anchorReportedIsoE" to JsonPrimitive(viaConfiguration.result.get(CaptureResult.SENSOR_SENSITIVITY)),
        )
        Log.i(TAG, "longExposure ${configuration.name} anchor: $result")
        result
    } catch (e: ProbeFailure) {
        Log.i(TAG, "longExposure ${configuration.name} anchor failed: ${e.message}")
        mapOf(
            "anchorError" to JsonObject(
                mapOf("errorCode" to (e.code?.let { JsonPrimitive(it) } ?: JsonNull), "error" to JsonPrimitive(e.message)),
            ),
        )
    }

    /** The frames of one step: reference at t / 2 before and after two frames at t, all at [iso]. */
    private class Shot(
        val iso: Int,
        val meteringSignal: Double?,
        val referenceBefore: PatchMeter.Reading,
        val frames: List<PatchMeter.Reading>,
        val referenceAfter: PatchMeter.Reading,
    )

    /**
     * Meters one frame at t / 2 and minimum ISO, chooses the ISO that puts that frame near [TARGET_SIGNAL_DN], shoots
     * the step at that ISO and judges it. With [steps] (the earlier working steps) the step is judged in the ladder and,
     * if it works, appended; with null it is judged on its own (continuation evidence). Returns null, without capturing
     * further, if a vendor tag was rejected.
     */
    private suspend fun measureStep(
        meter: PatchMeter,
        configuration: Configuration,
        recorder: TagRecorder,
        t: Long,
        isoRange: Range<Int>,
        base: Long,
        steps: MutableList<ExposureStep>?,
        onResult: (TotalCaptureResult) -> Unit,
    ): StepRecord? {
        val half = t / 2
        val metering = meter.read(half, isoRange.lower, 1, settingsFor(configuration, recorder, half, isoRange.lower)).single()
        onResult(metering.result)
        if (recorder.rejected.isNotEmpty()) return null
        val meteringSignal = meter.signal(metering)
        val shot = shoot(meter, configuration, recorder, t, chooseIso(meteringSignal, isoRange), meteringSignal)
        return judge(meter, configuration, shot, t, base, steps)
    }

    /** Reference at t / 2, two frames at t, reference at t / 2, all at [iso] through [configuration]. */
    private suspend fun shoot(
        meter: PatchMeter,
        configuration: Configuration,
        recorder: TagRecorder,
        t: Long,
        iso: Int,
        meteringSignal: Double?,
    ): Shot {
        val half = t / 2
        val before = meter.read(half, iso, 1, settingsFor(configuration, recorder, half, iso)).single()
        val frames = meter.read(t, iso, 2, settingsFor(configuration, recorder, t, iso))
        val after = meter.read(half, iso, 1, settingsFor(configuration, recorder, half, iso)).single()
        return Shot(iso, meteringSignal, before, frames, after)
    }

    /**
     * The step's outcome and evidence. References that disagree by more than 10% make it inconclusive ("scene not
     * steady"); otherwise their average is the reference signal. With [priorSteps] the rule judges it as the next
     * ladder step (and a working step is appended); with null it is judged on its own.
     */
    private fun judge(
        meter: PatchMeter,
        configuration: Configuration,
        shot: Shot,
        t: Long,
        base: Long,
        priorSteps: MutableList<ExposureStep>?,
    ): StepRecord {
        val half = t / 2
        val frames = shot.frames
        val before = meter.signal(shot.referenceBefore)
        val after = meter.signal(shot.referenceAfter)
        val bracket = bracketReference(before, after)
        val step = ExposureStep(
            requestedNs = t,
            reportedNs = frames.maxBy { abs(it.reportedExposureNs - t) }.reportedExposureNs,
            frameGapNs = frames[1].timestampNs - frames[0].timestampNs,
            signal = frames.sumOf { meter.signal(it) } / frames.size,
            referenceNs = half,
            referenceSignal = bracket.referenceSignal ?: ((before + after) / 2),
            patchMeanFractionOfWhite = frames.maxOf { it.planeMeans.max() / it.whiteLevel },
        )
        val requireReported = !configuration.stockProMode
        val outcome = when {
            bracket.reason != null -> StepOutcome(t, Verdict.INCONCLUSIVE, bracket.reason)
            priorSteps != null -> LongExposureVerdict.evaluate(base, priorSteps + step, requireReported).steps.last()
            else -> LongExposureVerdict.evaluate(base, listOf(step), requireReported).steps.single()
        }
        if (priorSteps != null && outcome.verdict == Verdict.WORKS) priorSteps += step
        val referenceUsable = step.referenceSignal.isFinite() && step.referenceSignal >= LongExposureVerdict.MIN_REFERENCE_SIGNAL_DN
        val effective = if (referenceUsable && step.signal.isFinite()) half * step.signal / step.referenceSignal else null
        fun Double.json() = if (isFinite()) JsonPrimitive(this) else JsonNull
        val references = listOf(shot.referenceBefore, shot.referenceAfter)
        val evidence = stepEvidence(
            step, shot.iso, outcome,
            "referenceSignalBefore" to before.json(),
            "referenceSignalAfter" to after.json(),
            "signalRatio" to (step.signal / step.referenceSignal).json(),
            "effectiveExposureNs" to (effective?.let { JsonPrimitive(it) } ?: JsonNull),
            "meteringSignal" to (shot.meteringSignal?.json() ?: JsonNull),
            "referenceNs" to JsonPrimitive(half),
            "referenceReportedNs" to JsonPrimitive(shot.referenceBefore.reportedExposureNs),
            "referenceReportedIso" to JsonPrimitive(shot.referenceBefore.result.get(CaptureResult.SENSOR_SENSITIVITY)),
            "referenceFrameDurationNs" to JsonPrimitive(shot.referenceBefore.result.get(CaptureResult.SENSOR_FRAME_DURATION)),
            "referenceTimestampsNs" to JsonArray(references.map { JsonPrimitive(it.timestampNs) }),
            "timestampsNs" to JsonArray(frames.map { JsonPrimitive(it.timestampNs) }),
            "reportedNsPerFrame" to JsonArray(frames.map { JsonPrimitive(it.reportedExposureNs) }),
            "reportedIso" to JsonArray(frames.map { JsonPrimitive(it.result.get(CaptureResult.SENSOR_SENSITIVITY)) }),
            "reportedFrameDurationNs" to JsonArray(frames.map { JsonPrimitive(it.result.get(CaptureResult.SENSOR_FRAME_DURATION)) }),
            "patchMeanFractionOfWhite" to JsonPrimitive(step.patchMeanFractionOfWhite),
            "planeMeans" to JsonArray(frames.map { r -> JsonArray(r.planeMeans.map { JsonPrimitive(it) }) }),
            "referencePlaneMeans" to JsonArray(references.map { r -> JsonArray(r.planeMeans.map { JsonPrimitive(it) }) }),
            "blackLevels" to JsonArray(frames[0].blackLevels.map { JsonPrimitive(it) }),
            "whiteLevel" to JsonPrimitive(frames[0].whiteLevel),
        )
        return StepRecord(outcome, evidence, shot)
    }

    /**
     * A step that could not be measured: a camera failure is does_not_work ("capture failed"); a measurement failure
     * such as missing frame metadata is inconclusive with its own message. The error code and message are recorded.
     */
    private fun failedStep(t: Long, verdict: Verdict, reason: String, e: ProbeFailure): StepRecord {
        val outcome = StepOutcome(t, verdict, reason)
        val fields = mapOf(
            "requestedNs" to JsonPrimitive(t),
            "reportedNs" to JsonNull,
            "frameGapNs" to JsonNull,
            "signal" to JsonNull,
            "referenceSignal" to JsonNull,
            "iso" to JsonNull,
            "verdict" to JsonPrimitive(verdictName(outcome.verdict)),
            "reason" to JsonPrimitive(reason),
            "referenceSignalBefore" to JsonNull,
            "referenceSignalAfter" to JsonNull,
            "signalRatio" to JsonNull,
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
        const val KEY_NOT_AVAILABLE = "key not available"
        const val REASON_CAPTURE_FAILED = "capture failed"
        const val REASON_MEASUREMENT_FAILED = "measurement failed"

        /** The rule's reason when a step's signal did not scale; only this failure gets continuation evidence. */
        const val REASON_SIGNAL_NOT_SCALED = "signal did not scale with exposure"

        /** The failing step is repeated at the previous ISO only if its long frames are predicted below this fraction of white. */
        const val REPEAT_MAX_FRACTION = 0.60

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

private const val EXPOSURE_PRIORITY = 1

/** The only `current_mode` value that may be set: the one the stock camera sends in Pro mode. */
private const val STOCK_PRO_MODE = 4

/** Under the stock Pro-mode route each frame takes about twice its exposure (measured 2T + 21 to 46 ms). */
private const val STOCK_PRO_FRAME_TIME_FACTOR = 2
private const val STOCK_PRO_FRAME_MARGIN_NS = 1_000_000_000L

/** The long exposure configurations in run order; "E" reproduces the stock Pro-mode request. */
internal val LONG_EXPOSURE_CONFIGURATIONS = listOf("A", "B", "C", "D", "E")
private const val STOCK_PRO_CONFIGURATION = "E"

/** The vendor tags long exposure configuration [configuration] sets for a capture at [exposureNs] and [iso]. */
internal fun longExposureTags(configuration: String, exposureNs: Long, iso: Int): List<TagSetting<*>> {
    val motCamera2 = TagSetting(VendorTags.MOTO_IS_MOTCAMERA2, Byte::class.javaObjectType, 1.toByte())
    val priority = listOf(
        TagSetting(VendorTags.QTI_SELECT_PRIORITY, Int::class.javaObjectType, EXPOSURE_PRIORITY),
        TagSetting(VendorTags.QTI_USE_ISO_EXP_PRIORITY, Long::class.javaObjectType, exposureNs),
    )
    return when (configuration) {
        "B" -> listOf(motCamera2)
        "C" -> priority
        "D" -> listOf(motCamera2) + priority
        "E" -> listOf(
            TagSetting(VendorTags.MOTO_EXP_PRI, Long::class.javaObjectType, exposureNs),
            TagSetting(VendorTags.MOTO_ISO_PRI, Long::class.javaObjectType, iso.toLong()),
            motCamera2,
            TagSetting(VendorTags.MOTO_CURRENT_MODE, Int::class.javaObjectType, STOCK_PRO_MODE),
            TagSetting(VendorTags.MOTO_IS_PRO_MODE, Byte::class.javaObjectType, 1.toByte()),
        )
        else -> emptyList()
    }
}

/** How long one frame at [exposureNs] takes under long exposure configuration [configuration] (null = none). */
internal fun longExposureFrameTimeNs(configuration: String?, exposureNs: Long): Long =
    if (configuration == STOCK_PRO_CONFIGURATION) exposureNs * STOCK_PRO_FRAME_TIME_FACTOR + STOCK_PRO_FRAME_MARGIN_NS else exposureNs

/** Capture settings that apply long exposure configuration [configuration] at [exposureNs] and [iso], recording tag acceptance. */
internal fun longExposureSettings(
    configuration: String,
    recorder: TagRecorder,
    exposureNs: Long,
    iso: Int,
): CaptureSettings.() -> CaptureSettings = {
    val tags = longExposureTags(configuration, exposureNs, iso)
    if (configuration == STOCK_PRO_CONFIGURATION) {
        copy(
            standardExposureControls = false,
            expectedFrameTimeNs = longExposureFrameTimeNs(configuration, exposureNs),
            requestExtras = { builder ->
                builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
                builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
                recorder.apply(builder, tags)
            },
        )
    } else {
        copy(requestExtras = { builder -> recorder.apply(builder, tags) })
    }
}

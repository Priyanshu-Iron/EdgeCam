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
            Configuration("A") { _, _ -> emptyList() },
            Configuration("B") { _, _ -> listOf(motCamera2) },
            Configuration("C") { t, _ -> priority(t) },
            Configuration("D") { t, _ -> listOf(motCamera2) + priority(t) },
            Configuration("E", stockProMode = true) { t, iso ->
                listOf(
                    TagSetting(VendorTags.MOTO_EXP_PRI, Long::class.javaObjectType, t),
                    TagSetting(VendorTags.MOTO_ISO_PRI, Long::class.javaObjectType, iso.toLong()),
                    motCamera2,
                    TagSetting(VendorTags.MOTO_CURRENT_MODE, Int::class.javaObjectType, STOCK_PRO_MODE),
                    TagSetting(VendorTags.MOTO_IS_PRO_MODE, Byte::class.javaObjectType, 1.toByte()),
                )
            },
        )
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

    /** Capture settings that apply [configuration] for a capture at [exposureNs] and [iso], recording tag acceptance. */
    private fun settingsFor(
        configuration: Configuration,
        recorder: TagRecorder,
        exposureNs: Long,
        iso: Int,
    ): CaptureSettings.() -> CaptureSettings = {
        val tags = configuration.tags(exposureNs, iso)
        if (configuration.stockProMode) {
            copy(
                standardExposureControls = false,
                expectedFrameTimeNs = exposureNs,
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
        val evidence = JsonObject(
            anchorEvidence + mapOf(
                "steps" to JsonArray(records.map { it.evidence }),
                "maxWorkingExposureNs" to JsonPrimitive(maxWorking),
            ) + recorder.evidence(firstResult, catalog),
        )
        return Ladder(evidence, records.firstOrNull()?.outcome, maxWorking, keysRejected = false)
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

    /**
     * Meters one frame at t / 2 and minimum ISO, chooses the ISO that puts that frame near [TARGET_SIGNAL_DN], then
     * captures a reference frame at t / 2 and two frames at t at that ISO, all through [configuration]. [steps] holds
     * the earlier working steps; the new step is appended to it. Returns null, without capturing further, if a vendor
     * tag was rejected.
     */
    private suspend fun measureStep(
        meter: PatchMeter,
        configuration: Configuration,
        recorder: TagRecorder,
        t: Long,
        isoRange: Range<Int>,
        base: Long,
        steps: MutableList<ExposureStep>,
        onResult: (TotalCaptureResult) -> Unit,
    ): StepRecord? {
        val half = t / 2
        val metering = meter.read(half, isoRange.lower, 1, settingsFor(configuration, recorder, half, isoRange.lower)).single()
        onResult(metering.result)
        if (recorder.rejected.isNotEmpty()) return null
        val meteringSignal = meter.signal(metering)
        val iso = chooseIso(meteringSignal, isoRange)
        val reference = meter.read(half, iso, 1, settingsFor(configuration, recorder, half, iso)).single()
        val frames = meter.read(t, iso, 2, settingsFor(configuration, recorder, t, iso))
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
        val outcome = LongExposureVerdict.evaluate(base, steps, requireReportedExposure = !configuration.stockProMode).steps.last()
        val referenceUsable = step.referenceSignal.isFinite() && step.referenceSignal >= LongExposureVerdict.MIN_REFERENCE_SIGNAL_DN
        val effective = if (referenceUsable && step.signal.isFinite()) half * step.signal / step.referenceSignal else null
        val evidence = stepEvidence(
            step, iso, outcome,
            "effectiveExposureNs" to (effective?.let { JsonPrimitive(it) } ?: JsonNull),
            "meteringSignal" to JsonPrimitive(meteringSignal),
            "referenceNs" to JsonPrimitive(half),
            "referenceReportedNs" to JsonPrimitive(reference.reportedExposureNs),
            "referenceReportedIso" to JsonPrimitive(reference.result.get(CaptureResult.SENSOR_SENSITIVITY)),
            "referenceFrameDurationNs" to JsonPrimitive(reference.result.get(CaptureResult.SENSOR_FRAME_DURATION)),
            "timestampsNs" to JsonArray(frames.map { JsonPrimitive(it.timestampNs) }),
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

        /** The only `current_mode` value that may be set: the one the stock camera sends in Pro mode. */
        const val STOCK_PRO_MODE = 4
        const val KEY_NOT_AVAILABLE = "key not available"
        const val REASON_CAPTURE_FAILED = "capture failed"
        const val REASON_MEASUREMENT_FAILED = "measurement failed"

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

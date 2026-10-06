package com.edgecam.camera.probe.tests

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.util.Log
import android.util.Range
import com.edgecam.camera.CameraFailure
import com.edgecam.camera.VendorTagInfo
import com.edgecam.camera.VendorTags
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import com.edgecam.core.probe.ProbeFailure
import com.edgecam.core.probe.ProbeTest
import com.edgecam.core.stats.RawStats
import com.edgecam.core.verdicts.InSensorHdrVerdict
import com.edgecam.core.verdicts.LongExposureVerdict
import kotlin.math.roundToLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Whether the Qualcomm in-sensor HDR and dual-gain keys change the RAW output (spec 4.3, procedure as re-specified in
 * fix rounds 1 and 2). Sessions of 8 frames at one manual exposure and ISO, the first frame discarded: one session per
 * key setting (keys as session parameters and on every request), with a baseline session before and after each. "mean" is the
 * patch signal (mean minus black level) averaged over the frames; "variance" is the per-frame-offset-detrended
 * temporal variance averaged over the four CFA planes. The exposure is a multiple of 50 ms where the scene allows,
 * so 50 Hz and 60 Hz flicker cancels within each frame.
 */
class InSensorHdrTest(private val env: ProbeEnvironment) : ProbeTest {
    override val name = ProbeTestNames.IN_SENSOR_HDR
    override val timeoutMs = 180_000L

    private class Setting(val name: String, val tags: List<TagSetting<*>>)

    /** Statistics over a session's kept frames, and the vendor HDR tag values each kept frame reported. */
    private class Measurement(
        val planeMeansPerFrame: List<List<Double>>,
        val variancePerPlane: List<Double>,
        val mean: Double,
        val whiteLevels: Set<Int>,
        val hdrTags: List<Map<String, String>>,
    ) {
        val variance: Double get() = variancePerPlane.average()

        fun evidence(): Map<String, JsonElement> = mapOf(
            "mean" to JsonPrimitive(mean),
            "variance" to JsonPrimitive(variance),
            "variancePerPlane" to JsonArray(variancePerPlane.map { JsonPrimitive(it) }),
            "planeMeansPerFrame" to JsonArray(planeMeansPerFrame.map { frame -> JsonArray(frame.map { JsonPrimitive(it) }) }),
            "whiteLevels" to JsonArray(whiteLevels.sorted().map { JsonPrimitive(it) }),
        )
    }

    /** The chosen manual settings and how they were found. */
    private class Exposure(val exposureNs: Long, val iso: Int, val flickerSafe: Boolean, val meteringSignal: Double)

    override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
        awaitSetup(INSTRUCTION)
        val characteristics = env.dumper.characteristics(cameraId)
        val exposureRange = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)) { "no exposure range" }
        val isoRange = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)) { "no ISO range" }
        val catalog = VendorTags.catalog(env.context)
        val hdrCatalog = catalog.filter { it.name.contains("hdr", ignoreCase = true) }
        val meter = PatchMeter(env, cameraId)

        var exposure = chooseExposure(meter, exposureRange, isoRange)
        var before = measure(meter, meter.read(exposure.exposureNs, exposure.iso, FRAMES), hdrCatalog)
        val atMaximum = exposure.exposureNs == exposureRange.upper && exposure.iso == isoRange.upper
        if (before.mean < LongExposureVerdict.MIN_REFERENCE_SIGNAL_DN && !atMaximum) {
            exposure = Exposure(exposureRange.upper, isoRange.upper, flickerSafe = false, meteringSignal = exposure.meteringSignal)
            before = measure(meter, meter.read(exposure.exposureNs, exposure.iso, FRAMES), hdrCatalog)
        }
        val exposureEvidence = JsonObject(
            mapOf(
                "exposureNs" to JsonPrimitive(exposure.exposureNs),
                "iso" to JsonPrimitive(exposure.iso),
                "flickerSafe" to JsonPrimitive(exposure.flickerSafe),
                "meteringSignal" to JsonPrimitive(exposure.meteringSignal),
            ),
        )
        Log.i(TAG, "inSensorHdr baseline 1: $exposureEvidence ${JsonObject(before.evidence())}")

        val settings = listOf(
            Setting("enableShdr", listOf(TagSetting(VendorTags.QTI_ENABLE_SHDR, Int::class.javaObjectType, 1))),
            Setting("inSensorShdr", listOf(TagSetting(VendorTags.QTI_IN_SENSOR_SHDR, Byte::class.javaObjectType, 1.toByte()))),
            Setting("enableHdrDcg", listOf(TagSetting(VendorTags.QTI_ENABLE_HDR_DCG, Int::class.javaObjectType, 1))),
            Setting(
                "numHdrExposure2",
                listOf(
                    TagSetting(VendorTags.QTI_NUM_HDR_EXPOSURE, Int::class.javaObjectType, 2),
                    TagSetting(VendorTags.QTI_ENABLE_SHDR, Int::class.javaObjectType, 1),
                ),
            ),
        )
        if (before.mean < LongExposureVerdict.MIN_REFERENCE_SIGNAL_DN) {
            val skipped = JsonObject(mapOf("skipped" to JsonPrimitive(REASON_DARK)))
            return TestResult(
                Verdict.INCONCLUSIVE,
                reason = REASON_DARK,
                evidence = JsonObject(
                    mapOf(
                        "exposure" to exposureEvidence,
                        "baselines" to JsonArray(listOf(JsonObject(before.evidence()))),
                        "settings" to JsonObject(settings.associate { it.name to skipped }),
                    ),
                ),
            )
        }

        // A baseline before and after every setting that runs: baseline, setting, baseline, setting, ..., baseline.
        // A setting whose keys were rejected is skipped and needs no baseline after it.
        val baselines = mutableListOf(before)
        val sessions = settings.map { setting ->
            val session = runSetting(meter, setting, exposure, hdrCatalog)
            if (session.recorder.rejected.isEmpty()) {
                baselines += measure(meter, meter.read(exposure.exposureNs, exposure.iso, FRAMES), hdrCatalog)
                Log.i(TAG, "inSensorHdr baseline ${baselines.size}: ${JsonObject(baselines.last().evidence())}")
            }
            setting to session
        }
        val outcomes = sessions.associate { (setting, session) -> setting.name to judge(session, baselines, catalog) }
        outcomes.forEach { (name, outcome) -> Log.i(TAG, "inSensorHdr $name: ${outcome.first}") }
        val verdicts = outcomes.values.mapNotNull { it.second }
        val working = outcomes.filterValues { it.second == Verdict.WORKS }.keys
        val evidence = JsonObject(
            mapOf(
                "exposure" to exposureEvidence,
                "baselines" to JsonArray(baselines.map { JsonObject(it.evidence()) }),
                "settings" to JsonObject(outcomes.mapValues { it.value.first }),
            ),
        )
        return when {
            working.isNotEmpty() ->
                TestResult(Verdict.WORKS, reason = "changed the RAW output: ${working.joinToString()}", evidence = evidence)
            Verdict.INCONCLUSIVE in verdicts ->
                TestResult(Verdict.INCONCLUSIVE, reason = "no setting changed the RAW output; some could not be judged", evidence = evidence)
            else -> TestResult(Verdict.DOES_NOT_WORK, reason = "no setting changed the RAW output", evidence = evidence)
        }
    }

    /**
     * Meters one frame at 100 ms and minimum ISO, then picks the longest of 50, 100, 150 and 200 ms (within the
     * advertised range) at which an ISO within range puts the patch near [TARGET_SIGNAL_DN]. If none can, takes the
     * nearest workable exposure at the minimum ISO (bright scene) or the maximum ISO (dark scene).
     */
    private suspend fun chooseExposure(meter: PatchMeter, exposureRange: Range<Long>, isoRange: Range<Int>): Exposure {
        val meteringNs = METER_NS.coerceIn(exposureRange.lower, exposureRange.upper)
        val signal = meter.signal(meter.read(meteringNs, isoRange.lower, 1).single())
        if (!(signal > MIN_METER_SIGNAL_DN)) return Exposure(exposureRange.upper, isoRange.upper, flickerSafe = false, meteringSignal = signal)
        val product = meteringNs.toDouble() * isoRange.lower * TARGET_SIGNAL_DN / signal
        val candidates = FLICKER_SAFE_NS.filter { it in exposureRange }
        candidates.lastOrNull { (product / it).roundToLong() in isoRange.lower.toLong()..isoRange.upper.toLong() }?.let {
            return Exposure(it, (product / it).roundToLong().toInt(), flickerSafe = true, meteringSignal = signal)
        }
        val bright = candidates.isEmpty() || product / candidates.first() < isoRange.lower
        val iso = if (bright) isoRange.lower else isoRange.upper
        val exposureNs = (product / iso).roundToLong().coerceIn(exposureRange.lower, exposureRange.upper)
        return Exposure(exposureNs, iso, flickerSafe = exposureNs in FLICKER_SAFE_NS, meteringSignal = signal)
    }

    /** The outcome of one setting's session before judging: its measurement, or the failure, with its tag record. */
    private class Session(val recorder: TagRecorder, val measurement: Measurement?, val firstResult: CaptureResult?, val failure: ProbeFailure?)

    private suspend fun runSetting(meter: PatchMeter, setting: Setting, exposure: Exposure, hdrCatalog: List<VendorTagInfo>): Session {
        val recorder = TagRecorder()
        return try {
            val readings = meter.read(exposure.exposureNs, exposure.iso, FRAMES) {
                copy(
                    sessionParameters = { builder -> recorder.apply(builder, setting.tags) },
                    requestExtras = { builder -> recorder.apply(builder, setting.tags) },
                )
            }
            Session(recorder, measure(meter, readings, hdrCatalog), readings.first().result, null)
        } catch (e: ProbeFailure) {
            Session(recorder, null, null, e)
        }
    }

    /**
     * A setting's evidence and verdict (null when skipped). The rule gets the minimum and maximum over all [baselineSessions]
     * as its baseline pairs, so both its repeatability check and its 3x-spread bar use the full baseline spread.
     */
    private fun judge(session: Session, baselineSessions: List<Measurement>, catalog: List<VendorTagInfo>): Pair<JsonObject, Verdict?> {
        val recorder = session.recorder
        if (recorder.rejected.isNotEmpty()) {
            return JsonObject(
                mapOf(
                    "skipped" to JsonPrimitive("key not available"),
                    "tagsRejected" to JsonArray(recorder.rejected.map { JsonPrimitive(it) }),
                ),
            ) to null
        }
        val means = baselineSessions.map { it.mean }
        val variances = baselineSessions.map { it.variance }
        val meanRange = means.min() to means.max()
        val varianceRange = variances.min() to variances.max()
        val baselines = mapOf(
            "baselineMeans" to JsonArray(listOf(JsonPrimitive(meanRange.first), JsonPrimitive(meanRange.second))),
            "baselineVariances" to JsonArray(listOf(JsonPrimitive(varianceRange.first), JsonPrimitive(varianceRange.second))),
        )
        val measured = session.measurement
        if (measured == null) {
            val failure = checkNotNull(session.failure)
            // Only a camera failure (the session did not configure or capture) says something about the key;
            // a measurement failure such as missing frame metadata does not.
            val (verdict, reason) = if (failure is CameraFailure) {
                Verdict.DOES_NOT_WORK to REASON_FAILED
            } else {
                Verdict.INCONCLUSIVE to (failure.message ?: "measurement failed")
            }
            return JsonObject(
                mapOf(
                    "verdict" to JsonPrimitive(verdictName(verdict)),
                    "reason" to JsonPrimitive(reason),
                    "mean" to JsonNull,
                    "variance" to JsonNull,
                    "whiteLevelChanged" to JsonNull,
                    "vendorHdrReported" to JsonNull,
                    "errorCode" to (failure.code?.let { JsonPrimitive(it) } ?: JsonNull),
                    "error" to JsonPrimitive(failure.message),
                ) + baselines + recorder.evidence(null, catalog),
            ) to verdict
        }
        val whiteLevelChanged = baselineSessions.none { it.whiteLevels == measured.whiteLevels }
        val changedHdrTags = changedTags(baselineSessions.flatMap { it.hdrTags }, measured.hdrTags)
        // The result echoes the keys this session set; an echo of the request is not the HAL reporting an HDR mode.
        val vendorHdrReported = changedHdrTags.keys.any { it !in recorder.accepted }
        val (verdict, reason) = InSensorHdrVerdict.evaluateWithRepeatability(
            errorCode = null,
            baselineMeans = meanRange,
            mean = measured.mean,
            baselineVariances = varianceRange,
            variance = measured.variance,
            whiteLevelChanged = whiteLevelChanged,
            vendorHdrReported = vendorHdrReported,
        )
        return JsonObject(
            mapOf(
                "verdict" to JsonPrimitive(verdictName(verdict)),
                "reason" to (reason?.let { JsonPrimitive(it) } ?: JsonNull),
                "whiteLevelChanged" to JsonPrimitive(whiteLevelChanged),
                "vendorHdrReported" to JsonPrimitive(vendorHdrReported),
                "errorCode" to JsonNull,
                "changedHdrTags" to JsonObject(changedHdrTags.mapValues { Json.parseToJsonElement(it.value) }),
            ) + measured.evidence() + baselines + recorder.evidence(session.firstResult, catalog),
        ) to verdict
    }

    /** Statistics over [readings] after discarding the first frame. */
    private fun measure(meter: PatchMeter, readings: List<PatchMeter.Reading>, hdrCatalog: List<VendorTagInfo>): Measurement {
        val kept = readings.drop(DISCARDED_FRAMES)
        return Measurement(
            planeMeansPerFrame = kept.map { it.planeMeans },
            variancePerPlane = (0 until 4).map { plane -> RawStats.temporalVarianceDetrended(kept.map { it.planes[plane] }) },
            mean = kept.sumOf { meter.signal(it) } / kept.size,
            whiteLevels = kept.map { it.whiteLevel }.toSet(),
            hdrTags = kept.map { VendorTags.resultTagsByName(it.result, hdrCatalog, VENDOR_PREFIXES) },
        )
    }

    private companion object {
        const val TAG = "EdgeCam"
        const val INSTRUCTION =
            "Rest the phone so it cannot move, pointed at a dim, evenly lit wall. Do not touch it until this test finishes."
        const val FRAMES = 8
        const val DISCARDED_FRAMES = 1
        const val METER_NS = 100_000_000L
        const val TARGET_SIGNAL_DN = 100.0

        /** A metering signal at or below this is treated as no signal: the scene is metered as dark. */
        const val MIN_METER_SIGNAL_DN = 1.0

        /** Multiples of 50 ms: whole periods of both 50 Hz and 60 Hz lighting flicker (10 ms and 8.33 ms). */
        val FLICKER_SAFE_NS = listOf(50_000_000L, 100_000_000L, 150_000_000L, 200_000_000L)
        const val REASON_DARK = "scene too dark"
        const val REASON_FAILED = "session failed"
        val VENDOR_PREFIXES = listOf("com.lenovo.moto.", "org.codeaurora.qcamera3.", "org.quic.camera")

        /**
         * Vendor HDR tags whose value in every frame of the setting differs from every value the tag had across the
         * baseline frames (absent counts as a value), with the setting's first-frame value ("absent" if missing).
         * Requiring a difference from all baseline values keeps per-frame counters from counting as an HDR report.
         */
        fun changedTags(baseline: List<Map<String, String>>, setting: List<Map<String, String>>): Map<String, String> {
            val names = (baseline + setting).flatMap { it.keys }.toSortedSet()
            return names.filter { name ->
                val before = baseline.map { it[name] }.toSet()
                setting.all { it[name] !in before }
            }.associateWith { name -> setting.first()[name] ?: "\"absent\"" }
        }
    }
}

package com.edgecam.camera.probe.tests

import android.hardware.camera2.CameraCharacteristics
import android.util.Log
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
 * Whether the Qualcomm in-sensor HDR and dual-gain session keys change the RAW output (spec 4.3). A baseline of four
 * frames at fixed manual settings is compared with four frames from one session per key setting. "mean" is the patch
 * signal (mean minus black level) averaged over the frames; "variance" is the temporal variance averaged over the
 * four CFA planes.
 */
class InSensorHdrTest(private val env: ProbeEnvironment) : ProbeTest {
    override val name = ProbeTestNames.IN_SENSOR_HDR
    override val timeoutMs = 180_000L

    private class Setting(val name: String, val tags: List<TagSetting<*>>)

    /** Patch statistics over a set of frames, and the vendor HDR tag values each frame reported. */
    private class Measurement(
        val mean: Double,
        val variance: Double,
        val whiteLevels: Set<Int>,
        val hdrTags: List<Map<String, String>>,
    )

    override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
        awaitSetup(INSTRUCTION)
        val characteristics = env.dumper.characteristics(cameraId)
        val exposureRange = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)) { "no exposure range" }
        val isoRange = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)) { "no ISO range" }
        val catalog = VendorTags.catalog(env.context)
        val hdrCatalog = catalog.filter { it.name.contains("hdr", ignoreCase = true) }
        val meter = PatchMeter(env, cameraId)

        // Meter at minimum ISO, lengthening the exposure first and raising the ISO only once the exposure is at its maximum.
        val meteringLog = mutableListOf<JsonElement>()
        var exposure = METER_START_NS.coerceIn(exposureRange.lower, exposureRange.upper)
        var iso = isoRange.lower
        for (pass in 1..METER_PASSES) {
            val signal = meter.signal(meter.read(exposure, iso, 1).single())
            meteringLog += JsonObject(mapOf("exposureNs" to JsonPrimitive(exposure), "iso" to JsonPrimitive(iso), "signal" to JsonPrimitive(signal)))
            if (signal in TARGET_LOW_DN..TARGET_HIGH_DN) break
            val product = exposure.toDouble() * iso * (if (signal > 1.0) TARGET_SIGNAL_DN / signal else MAX_METER_GAIN)
            val nextExposure = (product / isoRange.lower).roundToLong().coerceIn(exposureRange.lower, exposureRange.upper)
            val nextIso = (product / nextExposure).roundToLong().coerceIn(isoRange.lower.toLong(), isoRange.upper.toLong()).toInt()
            if (nextExposure == exposure && nextIso == iso) break
            exposure = nextExposure
            iso = nextIso
        }
        var baselineReadings = meter.read(exposure, iso, FRAMES)
        var baseline = measure(meter, baselineReadings, hdrCatalog)
        if (baseline.mean < LongExposureVerdict.MIN_REFERENCE_SIGNAL_DN && (exposure != exposureRange.upper || iso != isoRange.upper)) {
            exposure = exposureRange.upper
            iso = isoRange.upper
            baselineReadings = meter.read(exposure, iso, FRAMES)
            baseline = measure(meter, baselineReadings, hdrCatalog)
        }
        val baselineEvidence = JsonObject(
            mapOf(
                "exposureNs" to JsonPrimitive(exposure),
                "iso" to JsonPrimitive(iso),
                "mean" to JsonPrimitive(baseline.mean),
                "variance" to JsonPrimitive(baseline.variance),
                "whiteLevels" to JsonArray(baseline.whiteLevels.sorted().map { JsonPrimitive(it) }),
                "metering" to JsonArray(meteringLog),
            ),
        )
        Log.i(TAG, "inSensorHdr baseline $baselineEvidence")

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
        if (baseline.mean < LongExposureVerdict.MIN_REFERENCE_SIGNAL_DN) {
            val skipped = JsonObject(mapOf("skipped" to JsonPrimitive(REASON_DARK)))
            return TestResult(
                Verdict.INCONCLUSIVE,
                reason = REASON_DARK,
                evidence = JsonObject(
                    mapOf("baseline" to baselineEvidence, "settings" to JsonObject(settings.associate { it.name to skipped })),
                ),
            )
        }

        val outcomes = settings.associate { setting ->
            setting.name to trySetting(meter, setting, exposure, iso, baseline, catalog, hdrCatalog)
        }
        val working = outcomes.filterValues { it.second == Verdict.WORKS }.keys
        val evidence = JsonObject(
            mapOf("baseline" to baselineEvidence, "settings" to JsonObject(outcomes.mapValues { it.value.first })),
        )
        return if (working.isNotEmpty()) {
            TestResult(Verdict.WORKS, reason = "changed the RAW output: ${working.joinToString()}", evidence = evidence)
        } else {
            TestResult(Verdict.DOES_NOT_WORK, reason = "no setting changed the RAW output", evidence = evidence)
        }
    }

    /** One session with [setting] in its session parameters: its evidence and verdict (null when skipped). */
    private suspend fun trySetting(
        meter: PatchMeter,
        setting: Setting,
        exposure: Long,
        iso: Int,
        baseline: Measurement,
        catalog: List<VendorTagInfo>,
        hdrCatalog: List<VendorTagInfo>,
    ): Pair<JsonObject, Verdict?> {
        val recorder = TagRecorder()
        val readings = try {
            meter.read(exposure, iso, FRAMES) { copy(sessionParameters = { builder -> recorder.apply(builder, setting.tags) }) }
        } catch (e: ProbeFailure) {
            if (recorder.rejected.isNotEmpty()) return skipped(recorder) to null
            val evidence = JsonObject(
                mapOf(
                    "verdict" to JsonPrimitive(verdictName(Verdict.DOES_NOT_WORK)),
                    "reason" to JsonPrimitive(REASON_FAILED),
                    "mean" to JsonNull,
                    "variance" to JsonNull,
                    "baselineMean" to JsonPrimitive(baseline.mean),
                    "baselineVariance" to JsonPrimitive(baseline.variance),
                    "whiteLevelChanged" to JsonNull,
                    "vendorHdrReported" to JsonNull,
                    "errorCode" to (e.code?.let { JsonPrimitive(it) } ?: JsonNull),
                    "error" to JsonPrimitive(e.message),
                ) + recorder.evidence(null, catalog),
            )
            Log.i(TAG, "inSensorHdr ${setting.name}: $evidence")
            return evidence to Verdict.DOES_NOT_WORK
        }
        if (recorder.rejected.isNotEmpty()) return skipped(recorder) to null
        val measured = measure(meter, readings, hdrCatalog)
        val whiteLevelChanged = measured.whiteLevels != baseline.whiteLevels
        val changedHdrTags = changedTags(baseline.hdrTags, measured.hdrTags)
        val (verdict, reason) = InSensorHdrVerdict.evaluate(
            errorCode = null,
            baselineMean = baseline.mean,
            mean = measured.mean,
            baselineVariance = baseline.variance,
            variance = measured.variance,
            whiteLevelChanged = whiteLevelChanged,
            vendorHdrReported = changedHdrTags.isNotEmpty(),
        )
        val evidence = JsonObject(
            mapOf(
                "verdict" to JsonPrimitive(verdictName(verdict)),
                "reason" to (reason?.let { JsonPrimitive(it) } ?: JsonNull),
                "mean" to JsonPrimitive(measured.mean),
                "variance" to JsonPrimitive(measured.variance),
                "baselineMean" to JsonPrimitive(baseline.mean),
                "baselineVariance" to JsonPrimitive(baseline.variance),
                "whiteLevelChanged" to JsonPrimitive(whiteLevelChanged),
                "vendorHdrReported" to JsonPrimitive(changedHdrTags.isNotEmpty()),
                "errorCode" to JsonNull,
                "whiteLevels" to JsonArray(measured.whiteLevels.sorted().map { JsonPrimitive(it) }),
                "changedHdrTags" to JsonObject(changedHdrTags.mapValues { Json.parseToJsonElement(it.value) }),
            ) + recorder.evidence(readings.first().result, catalog),
        )
        Log.i(TAG, "inSensorHdr ${setting.name}: $evidence")
        return evidence to verdict
    }

    private fun skipped(recorder: TagRecorder) = JsonObject(
        mapOf(
            "skipped" to JsonPrimitive("key not available"),
            "tagsRejected" to JsonArray(recorder.rejected.map { JsonPrimitive(it) }),
        ),
    )

    private fun measure(meter: PatchMeter, readings: List<PatchMeter.Reading>, hdrCatalog: List<VendorTagInfo>): Measurement =
        Measurement(
            mean = readings.sumOf { meter.signal(it) } / readings.size,
            variance = (0 until 4).sumOf { plane -> RawStats.temporalVariance(readings.map { it.planes[plane] }) } / 4,
            whiteLevels = readings.map { it.whiteLevel }.toSet(),
            hdrTags = readings.map { VendorTags.resultTagsByName(it.result, hdrCatalog, VENDOR_PREFIXES) },
        )

    private companion object {
        const val TAG = "EdgeCam"
        const val INSTRUCTION =
            "Rest the phone so it cannot move, pointed at a dim, evenly lit wall. Do not touch it until this test finishes."
        const val FRAMES = 4
        const val METER_START_NS = 10_000_000L
        const val METER_PASSES = 4
        const val TARGET_SIGNAL_DN = 100.0
        const val TARGET_LOW_DN = 70.0
        const val TARGET_HIGH_DN = 140.0

        /** Exposure-times-ISO multiplier for a metering frame with no measurable signal. */
        const val MAX_METER_GAIN = 64.0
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

package com.edgecam.camera.calibration

import android.hardware.camera2.CameraCharacteristics
import com.edgecam.camera.BurstCapturer
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.camera.probe.tests.PatchMeter
import com.edgecam.camera.probe.tests.rawFormat
import com.edgecam.core.BurstStore
import com.edgecam.core.InsufficientSpaceException
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import com.edgecam.core.calibration.CalibrationRunJson
import com.edgecam.core.calibration.CalibrationRunStore
import com.edgecam.core.calibration.CalibrationSetRecord
import com.edgecam.core.probe.ProbeTest
import com.edgecam.core.verdicts.IspVerdict
import kotlinx.serialization.json.JsonPrimitive

object CalibrationSteps {
    const val DARK_NOISE = "darkNoise"
    const val DARK_LADDER = "darkLadder"
    const val FLAT_FIELD = "flatField"
    val DARK_SESSION = listOf(DARK_NOISE, DARK_LADDER)
    val FLAT_SESSION = listOf(FLAT_FIELD)

    /**
     * The steps named in [names], in that order. env.capturer must write into run.burstsDir (the caller builds that
     * environment with [forRun]). [isoOverride] and [burstStore] are for tests: the planned ISOs, and the store whose
     * free space is checked before the first capture.
     */
    fun forSession(
        env: ProbeEnvironment,
        run: CalibrationRunStore,
        names: List<String>,
        isoOverride: List<Int>? = null,
        burstStore: BurstStore = BurstStore(run.burstsDir),
    ): List<ProbeTest> = names.map { name ->
        when (name) {
            DARK_NOISE -> DarkNoiseStep(env, run, isoOverride, burstStore)
            DARK_LADDER -> DarkLadderStep(env, run, isoOverride, burstStore)
            FLAT_FIELD -> FlatFieldStep(env, run, isoOverride, burstStore)
            else -> throw IllegalArgumentException("unknown calibration step $name")
        }
    }

    /** A copy of env whose capturer's BurstStore is rooted at run.burstsDir. */
    fun forRun(env: ProbeEnvironment, run: CalibrationRunStore): ProbeEnvironment =
        ProbeEnvironment(
            env.context, env.dumper, BurstCapturer(env.context, env.gyro, env.thermal, BurstStore(run.burstsDir)),
            env.gyro, env.thermal, env.profiles,
        )
}

/** What every step reads from the camera and the saved longExposure result before planning. */
internal class StepFacts(
    val format: Int,
    val isoMin: Int,
    val isoMax: Int,
    val minExposureNs: Long,
    val standardMaxNs: Long,
    val longExposure: LongExposureFacts,
    val bytesPerFrame: Long,
) {
    fun evidence(records: List<CalibrationSetRecord>, extra: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap()) =
        stepEvidence(records, isoMin, isoMax, standardMaxNs, longExposure, extra)

    /** The step's result from its records (spec 5: works only if every planned set is ok or partial). */
    fun result(records: List<CalibrationSetRecord>, extra: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap()): TestResult {
        val (verdict, reason) = stepVerdict(records)
        return TestResult(verdict, reason = reason, evidence = evidence(records, extra))
    }

    /**
     * does_not_work with the bytes needed, before (or instead of) capturing; [records] are the sets kept so far. Marked
     * incomplete: once space is freed, Continue retries the step.
     */
    fun refusal(
        e: InsufficientSpaceException,
        records: List<CalibrationSetRecord>,
        extra: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    ): TestResult = interrupted(
        Verdict.DOES_NOT_WORK, e.message, records,
        extra + mapOf("neededBytes" to JsonPrimitive(e.neededBytes), "availableBytes" to JsonPrimitive(e.availableBytes)),
    )

    /** A step that stopped before its last set: [records] kept, marked incomplete so Continue retries it. */
    fun interrupted(
        verdict: Verdict,
        reason: String?,
        records: List<CalibrationSetRecord>,
        extra: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    ): TestResult = TestResult(verdict, reason = reason, evidence = CalibrationRunJson.markIncomplete(evidence(records, extra)))
}

internal fun stepFacts(env: ProbeEnvironment, cameraId: String): StepFacts {
    val characteristics = env.dumper.characteristics(cameraId)
    val format = rawFormat(env, cameraId)
    val exposure = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)) { "no exposure range" }
    val iso = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)) { "no ISO range" }
    val map = checkNotNull(characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)) { "no stream configuration map" }
    val size = checkNotNull(map.getOutputSizes(format)?.maxByOrNull { it.width.toLong() * it.height }) { "no RAW size" }
    val evidence = env.profiles.load()?.cameras?.get(cameraId)?.tests?.get(ProbeTestNames.LONG_EXPOSURE)?.evidence
    return StepFacts(
        format = format,
        isoMin = iso.lower,
        isoMax = iso.upper,
        minExposureNs = exposure.lower,
        standardMaxNs = exposure.upper,
        longExposure = longExposureFacts(evidence, exposure.upper),
        bytesPerFrame = size.width.toLong() * size.height * 2,
    )
}

internal const val DARK_INSTRUCTION = "Cover the rear cameras completely, in a dark room. Keep them covered until asked."
internal const val NOT_DARK_INSTRUCTION = "It is not dark enough. Cover the lens fully and dim the room."
internal const val REASON_NOT_DARK = "dark frames are not dark"
private const val DARK_CHECK_EXPOSURE_NS = 10_000_000L

/**
 * Spec 5.1 check: one metering frame at [iso] and 10 ms (nothing saved); a centre signal above
 * [IspVerdict.MAX_DARK_SIGNAL_DN] prompts once more and meters again. Returns the last signal and whether it is dark.
 */
internal suspend fun darkCheck(
    env: ProbeEnvironment,
    cameraId: String,
    iso: Int,
    awaitSetup: suspend (String) -> Unit,
): Pair<Double, Boolean> {
    val meter = PatchMeter(env, cameraId)
    suspend fun signal() = meter.signal(meter.read(DARK_CHECK_EXPOSURE_NS, iso, 1).single())
    var dn = signal()
    if (dn <= IspVerdict.MAX_DARK_SIGNAL_DN) return dn to true
    awaitSetup(NOT_DARK_INSTRUCTION)
    dn = signal()
    return dn to (dn <= IspVerdict.MAX_DARK_SIGNAL_DN)
}

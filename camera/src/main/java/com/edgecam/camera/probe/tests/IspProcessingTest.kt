package com.edgecam.camera.probe.tests

import android.hardware.camera2.CameraCharacteristics
import android.util.Log
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import com.edgecam.core.probe.ProbeTest
import com.edgecam.core.verdicts.IsoPlaneMeasurement
import com.edgecam.core.verdicts.IspVerdict
import kotlinx.serialization.json.JsonObject

/**
 * Whether the RAW output is free of denoising, sharpening and clipping below black (spec 4.5): a dark set (lens
 * covered) and a flat set (white screen behind paper) per ISO, 8 frames each, both saved as bursts for the PC check.
 */
class IspProcessingTest(private val env: ProbeEnvironment) : ProbeTest {
    override val name = ProbeTestNames.RAW_IS_CLEAN
    override val timeoutMs = 900_000L

    /** What the flat set at one ISO measured: its frames, or null when the patch could not be brought to range. */
    private class Flat(val set: CapturedSet, val inRange: Boolean)

    override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
        val characteristics = env.dumper.characteristics(cameraId)
        val exposureRange = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)) { "no exposure range" }
        val isoRange = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)) { "no ISO range" }
        val isos = ispIsos(isoRange.lower, isoRange.upper)
        if (isos.isEmpty()) {
            return TestResult(Verdict.INCONCLUSIVE, reason = "none of the ISOs ${ISP_ISOS.joinToString()} is within the advertised range $isoRange")
        }
        val meter = PatchMeter(env, cameraId)

        awaitSetup(DARK_INSTRUCTION)
        val darkSets = isos.associateWith { iso -> captureSavedSet(env, meter, cameraId, DARK_EXPOSURE_NS, iso, FRAMES) }

        awaitSetup(FLAT_INSTRUCTION)
        val flatSets = linkedMapOf<Int, Flat>()
        for ((position, iso) in isos.withIndex()) {
            var metered = meterFlat(meter, iso, exposureRange.lower, exposureRange.upper)
            if (metered.tooBright) {
                awaitSetup("Too bright at ISO $iso. Lower the screen brightness or add a sheet of paper.")
                metered = meterFlat(meter, iso, exposureRange.lower, exposureRange.upper)
            }
            val set = captureSavedSet(env, meter, cameraId, metered.exposureNs, iso, FRAMES, withShading = position == 0)
            flatSets[iso] = Flat(set, metered.inRange)
            Log.i(TAG, "rawIsClean flat ISO $iso: ${metered.exposureNs} ns, fraction ${metered.fraction}, in range ${metered.inRange}")
        }

        val measurements = isos.flatMap { iso ->
            val dark = darkSets.getValue(iso)
            val flat = flatSets.getValue(iso)
            measureIso(
                iso,
                DarkPlanes(dark.frames, dark.blackLevels),
                if (flat.inRange) FlatPlanes(flat.set.frames, flat.set.blackLevels, flat.set.whiteLevel, flat.set.noiseProfile) else null,
            )
        }
        val outcome = IspVerdict.evaluate(measurements)
        val shading = flatSets.getValue(isos.first()).set.cornerToCentre.orEmpty()
        val evidence = ispEvidence(
            measurements,
            outcome,
            shading,
            blackLevelOffsets(measurements),
            darkBursts = isos.map { darkSets.getValue(it).burstFolder },
            flatBursts = isos.map { flatSets.getValue(it).set.burstFolder },
        )
        Log.i(TAG, "rawIsClean: ${outcome.verdict} ${outcome.reason} ${JsonObject(evidence)}")
        return TestResult(outcome.verdict, reason = outcome.reason, evidence = JsonObject(evidence))
    }

    /** The mean over planes of each ISO's dark signal: how far the dark frames sit above the reported black level. */
    private fun blackLevelOffsets(measurements: List<IsoPlaneMeasurement>): Map<Int, Double> =
        measurements.groupBy { it.iso }.mapValues { (_, planes) -> planes.map { it.darkSignalDn }.average() }

    private class Metered(val exposureNs: Long, val fraction: Double, val range: Double) {
        val inRange get() = flatInRange(fraction)
        val tooBright get() = fraction > FLAT_MAX_FRACTION
    }

    /**
     * Single-frame metering at [iso], starting from 10 ms, until the patch mean is 30 to 50% of the range (aimed at
     * 40%) or the exposure stops changing. The returned exposure is the last one metered, with its fraction.
     */
    private suspend fun meterFlat(meter: PatchMeter, iso: Int, lowerNs: Long, upperNs: Long): Metered {
        var exposureNs = METER_START_NS.coerceIn(lowerNs, upperNs)
        var metered: Metered
        var step = 0
        do {
            val reading = meter.read(exposureNs, iso, 1).single()
            val signal = meter.signal(reading)
            val range = reading.whiteLevel - reading.blackLevels.average()
            metered = Metered(exposureNs, signal / range, range)
            val next = nextFlatExposureNs(exposureNs, signal, FLAT_TARGET_FRACTION * range, lowerNs, upperNs)
            if (metered.inRange || next == exposureNs) break
            exposureNs = next
        } while (++step < MAX_METERING_STEPS)
        return metered
    }

    private companion object {
        const val TAG = "EdgeCam"
        const val FRAMES = 8
        const val DARK_EXPOSURE_NS = 10_000_000L
        const val METER_START_NS = 10_000_000L
        const val MAX_METERING_STEPS = 4
        const val DARK_INSTRUCTION = "Cover the rear cameras completely, in a dark room. Keep them covered until asked."
        const val FLAT_INSTRUCTION =
            "Open a blank white page on a laptop screen at full brightness. Lay two sheets of white paper on the screen " +
                "and hold the phone's camera flat against the paper."
    }
}

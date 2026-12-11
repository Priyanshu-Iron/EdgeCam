package com.edgecam.camera.probe.tests

import com.edgecam.core.stats.Plane
import com.edgecam.core.stats.RawFrame
import com.edgecam.core.stats.RawStats
import com.edgecam.core.verdicts.HotPixelFinding
import com.edgecam.core.verdicts.IsoPlaneMeasurement
import com.edgecam.core.verdicts.IspOutcome
import com.edgecam.core.verdicts.IspVerdict
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/*
 * The arithmetic of the ISP processing test (spec 4.5) and the hot pixel test (spec 4.6), apart from Camera2 so it can
 * be unit tested on the JVM: ISO selection, per-ISO and plane measurements, corner-to-centre shading, flat exposure
 * metering, hot pixel counts, the hot pixel exposure choice and the evidence maps.
 */

/** The ISOs the ISP test would like to run, before limiting to the advertised range. */
internal val ISP_ISOS = listOf(100, 400, 1600, 6400, 12800, 25600)

/** [ISP_ISOS] within the advertised sensitivity range [lower]..[upper]. */
internal fun ispIsos(lower: Int, upper: Int): List<Int> = ISP_ISOS.filter { it in lower..upper }

/** A dark set at one ISO: [frames] each hold the four colour planes of the metered patch; [blackLevels] per plane. */
internal class DarkPlanes(val frames: List<List<Plane>>, val blackLevels: List<Double>)

/** A flat set at one ISO, with the first frame's noise profile (S, O) per plane and the white level. */
internal class FlatPlanes(
    val frames: List<List<Plane>>,
    val blackLevels: List<Double>,
    val whiteLevel: Int,
    val noiseProfile: List<Pair<Double, Double>>,
)

/**
 * One measurement per colour plane for [iso]. [flat] is null when the flat set could not reach range, or its noise
 * profile has fewer than four entries: the variance ratio is then null. Needs at least two dark frames.
 */
internal fun measureIso(iso: Int, dark: DarkPlanes, flat: FlatPlanes?): List<IsoPlaneMeasurement> {
    require(dark.frames.size >= 2) { "a dark set needs at least 2 frames, has ${dark.frames.size}" }
    return (0 until 4).map { plane ->
        val darkPlanes = dark.frames.map { it[plane] }
        val black = dark.blackLevels[plane]
        IsoPlaneMeasurement(
            iso = iso,
            plane = plane,
            darkSignalDn = darkPlanes.map { RawStats.mean(it) }.average() - black,
            varianceRatio = flat?.let { varianceRatio(it, plane) },
            corrH = RawStats.neighbourCorrelation(darkPlanes[0], darkPlanes[1], 1, 0),
            corrV = RawStats.neighbourCorrelation(darkPlanes[0], darkPlanes[1], 0, 1),
            emptyBinShare = RawStats.emptyBinShare(darkPlanes),
            clippedBelowBlack = darkPlanes.none { p -> p.values.any { it < black } },
        )
    }
}

private fun varianceRatio(flat: FlatPlanes, plane: Int): Double? {
    val profile = flat.noiseProfile.getOrNull(plane) ?: return null
    if (flat.frames.size < 2) return null
    val planes = flat.frames.map { it[plane] }
    val black = flat.blackLevels[plane]
    val signal = planes.map { RawStats.mean(it) }.average() - black
    val predicted = RawStats.predictedVarianceDn(profile.first, profile.second, signal, flat.whiteLevel - black)
    return RawStats.temporalVariance(planes) / predicted
}

/**
 * Per colour plane: the mean signal (above black) of the four [patch]-pixel corner patches over the centre patch's.
 * Patch origins are even so they sit on the CFA pattern.
 */
internal fun cornerToCentreRatios(frame: RawFrame, blackLevels: List<Double>, patch: Int = 512): List<Double> {
    val right = (frame.width - patch) and 1.inv()
    val bottom = (frame.height - patch) and 1.inv()
    val corners = listOf(0 to 0, right to 0, 0 to bottom, right to bottom).map { (x, y) ->
        RawStats.patchPlanes(frame, x, y, patch, patch).map { RawStats.mean(it) }
    }
    val (cx, cy) = RawStats.centreOrigin(frame.width, frame.height, patch)
    val centre = RawStats.patchPlanes(frame, cx, cy, patch, patch).map { RawStats.mean(it) }
    return (0 until 4).map { plane ->
        val cornerSignal = corners.map { it[plane] - blackLevels[plane] }.average()
        cornerSignal / (centre[plane] - blackLevels[plane])
    }
}

/** The flat patch mean aimed for, as a fraction of the range white - black. */
internal const val FLAT_TARGET_FRACTION = 0.40
internal const val FLAT_MIN_FRACTION = 0.30
internal const val FLAT_MAX_FRACTION = 0.50

internal fun flatInRange(fraction: Double): Boolean = fraction in FLAT_MIN_FRACTION..FLAT_MAX_FRACTION

/** The exposure that would put the patch at [targetSignal], given [signal] at [currentNs], within [lowerNs]..[upperNs]. */
internal fun nextFlatExposureNs(currentNs: Long, signal: Double, targetSignal: Double, lowerNs: Long, upperNs: Long): Long {
    if (!(signal > 0.0)) return upperNs
    return (currentNs * targetSignal / signal).roundToLong().coerceIn(lowerNs, upperNs)
}

private fun finite(value: Double): JsonElement = if (value.isFinite()) JsonPrimitive(value) else JsonNull

/** The ISP test's evidence: the measurements, the outcome's lists, shading, black level offsets and the burst folders. */
internal fun ispEvidence(
    measurements: List<IsoPlaneMeasurement>,
    outcome: IspOutcome,
    cornerToCentreRatio: List<Double>,
    blackLevelOffsetDn: Map<Int, Double>,
    darkBursts: List<String>,
    flatBursts: List<String>,
): Map<String, JsonElement> = mapOf(
    "measurements" to JsonArray(
        measurements.map {
            JsonObject(
                mapOf(
                    "iso" to JsonPrimitive(it.iso),
                    "plane" to JsonPrimitive(it.plane),
                    "darkSignalDn" to finite(it.darkSignalDn),
                    "varianceRatio" to (it.varianceRatio?.let(::finite) ?: JsonNull),
                    "corrH" to finite(it.corrH),
                    "corrV" to finite(it.corrV),
                    "emptyBinShare" to finite(it.emptyBinShare),
                    "clippedBelowBlack" to JsonPrimitive(it.clippedBelowBlack),
                ),
            )
        },
    ),
    "denoisedIsos" to JsonArray(outcome.denoisedIsos.map { JsonPrimitive(it) }),
    "sharpenedIsos" to JsonArray(outcome.sharpenedIsos.map { JsonPrimitive(it) }),
    "clippedIsos" to JsonArray(outcome.clippedIsos.map { JsonPrimitive(it) }),
    "digitalGainFromIso" to (outcome.digitalGainFromIso?.let { JsonPrimitive(it) } ?: JsonNull),
    "cornerToCentreRatio" to JsonArray(cornerToCentreRatio.map(::finite)),
    "shadingApplied" to JsonPrimitive(cornerToCentreRatio.isNotEmpty() && IspVerdict.shadingApplied(cornerToCentreRatio.min())),
    "blackLevelOffsetDn" to JsonObject(blackLevelOffsetDn.entries.associate { (iso, offset) -> iso.toString() to finite(offset) }),
    "darkBursts" to JsonArray(darkBursts.map { JsonPrimitive(it) }),
    "flatBursts" to JsonArray(flatBursts.map { JsonPrimitive(it) }),
    "unmeasuredIsos" to JsonArray(outcome.unmeasuredIsos.map { JsonPrimitive(it) }),
)

/** The hot pixel test's capture: exposure, ISO, and the long exposure configuration whose request extras to apply (null = none). */
internal data class HotPixelPlan(val exposureNs: Long, val iso: Int, val configuration: String?)

internal const val HOT_PIXEL_ISO = 1600

/** Frames per hot pixel burst; the test captures two bursts (mode off, then high quality). */
internal const val HOT_PIXEL_BURST_FRAMES = 8
private const val HOT_PIXEL_BURSTS = 2

/**
 * Requests a hot pixel burst has with the camera at once. On the Edge 70 the stock Pro route (configuration E) fails
 * five requests of a burst of 7 or more at 1.5-2 s exposure (onCaptureFailed, buffers lost, no onCaptureStarted);
 * bursts of up to 6 and the same 8 frames submitted 4 (or 3, or 1) at a time all complete.
 */
internal const val HOT_PIXEL_REQUESTS_IN_FLIGHT = 4

/** Why a hot pixel burst of [expected] frames cannot be measured, or null: frames missing, else metadata missing. */
internal fun hotPixelBurstShortfall(captured: Int, withMetadata: Int, expected: Int): String? = when {
    captured < expected -> "$captured of $expected frames captured"
    withMetadata < expected -> "frame metadata missing"
    else -> null
}
private const val HOT_PIXEL_MIN_TIMEOUT_MS = 600_000L
/** Per frame beyond its exposure: readout, the DNG write and the copy onto the heap. */
private const val HOT_PIXEL_FRAME_OVERHEAD_MS = 3_000L
/** Two sessions, AE convergence and the median passes. */
private const val HOT_PIXEL_MARGIN_MS = 120_000L
private const val HOT_PIXEL_HEAP_HEADROOM = 1.2

/**
 * The hot pixel test's time budget for [plan]: 16 frames of the plan's frame time (the stock Pro configuration takes
 * longer than its exposure), each with [HOT_PIXEL_FRAME_OVERHEAD_MS], plus [HOT_PIXEL_MARGIN_MS]; never below 10 min.
 */
internal fun hotPixelTimeoutMs(plan: HotPixelPlan): Long {
    val frameMs = longExposureFrameTimeNs(plan.configuration, plan.exposureNs) / 1_000_000
    val frames = (HOT_PIXEL_BURSTS * HOT_PIXEL_BURST_FRAMES).toLong()
    return maxOf(HOT_PIXEL_MIN_TIMEOUT_MS, frames * (frameMs + HOT_PIXEL_FRAME_OVERHEAD_MS) + HOT_PIXEL_MARGIN_MS)
}

/** Whether [frames] full [width] x [height] 16-bit frames, with 20% headroom, fit in [availableBytes] of heap. */
internal fun hotPixelFramesFit(width: Int, height: Int, frames: Int, availableBytes: Long): Boolean =
    availableBytes >= frames.toLong() * width * height * Short.SIZE_BYTES * HOT_PIXEL_HEAP_HEADROOM

/**
 * The longest working exposure and best configuration of a saved longExposure result's [longExposureEvidence], or
 * [advertisedMaxNs] with no extras when there is none (or its values are unusable); ISO 1600 limited to the range.
 */
internal fun hotPixelPlan(longExposureEvidence: JsonObject?, advertisedMaxNs: Long, isoLower: Int, isoUpper: Int): HotPixelPlan {
    val saved = (longExposureEvidence?.get("maxWorkingExposureNs") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
    val configuration = (longExposureEvidence?.get("bestConfiguration") as? JsonPrimitive)?.contentOrNull
        ?.takeIf { it in LONG_EXPOSURE_CONFIGURATIONS }
    val iso = HOT_PIXEL_ISO.coerceIn(isoLower, isoUpper)
    return if (saved != null) HotPixelPlan(saved, iso, configuration) else HotPixelPlan(advertisedMaxNs, iso, null)
}

/**
 * The per-pixel lower temporal median of colour plane [plane] (CFA positions (0,0), (0,1), (1,0), (1,1)) over [frames],
 * each a row-major [width] x [height] sample array. Needs [width] and [height] even.
 */
internal fun temporalMedianPlane(frames: List<ShortArray>, width: Int, height: Int, plane: Int): Plane {
    val pw = width / 2
    val ph = height / 2
    val rowParity = plane / 2
    val colParity = plane % 2
    val scratch = IntArray(frames.size)
    val medians = IntArray(pw * ph)
    for (j in 0 until ph) {
        val rowStart = (2 * j + rowParity) * width + colParity
        for (i in 0 until pw) {
            val index = rowStart + 2 * i
            for (k in frames.indices) scratch[k] = frames[k][index].toInt() and 0xFFFF
            scratch.sort()
            medians[j * pw + i] = scratch[(scratch.size - 1) / 2]
        }
    }
    return Plane(pw, ph, medians)
}

/**
 * [RawStats.hotPixelCount] over the full frames, summed over the four planes. Each plane's temporal medians are
 * computed first and passed as a single plane (the median of one value is itself), so no frame is unpacked into
 * 32-bit planes.
 */
internal fun hotPixelCountOfFrames(frames: List<ShortArray>, width: Int, height: Int): Int =
    (0 until 4).sumOf { RawStats.hotPixelCount(listOf(temporalMedianPlane(frames, width, height, it))) }

/** The hot pixel test's evidence. */
internal fun hotPixelEvidence(
    offCount: Int,
    onCount: Int,
    darkSignalDn: Double,
    exposureNs: Long,
    iso: Int,
    finding: HotPixelFinding,
    bursts: List<String>,
): Map<String, JsonElement> = mapOf(
    "offCount" to JsonPrimitive(offCount),
    "onCount" to JsonPrimitive(onCount),
    "darkSignalDn" to finite(darkSignalDn),
    "exposureNs" to JsonPrimitive(exposureNs),
    "iso" to JsonPrimitive(iso),
    "finding" to JsonPrimitive(finding.name),
    "bursts" to JsonArray(bursts.map { JsonPrimitive(it) }),
)

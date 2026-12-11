package com.edgecam.camera.probe.tests

import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Pure arithmetic and evidence of the OIS capture probe (spec 4.7); the camera work is in [OisCaptureTest]. */
internal const val OIS_MAX_EXPOSURE_NS = 4_000_000L // 1/250 s

/** Focal length in pixels of the full pixel array: focal length / pixel pitch. */
internal fun focalLengthPx(focalLengthMm: Double, physicalWidthMm: Double, pixelArrayWidth: Int): Double {
    require(focalLengthMm.isFinite() && focalLengthMm > 0) { "focal length $focalLengthMm mm is not usable" }
    require(physicalWidthMm.isFinite() && physicalWidthMm > 0) { "physical sensor width $physicalWidthMm mm is not usable" }
    require(pixelArrayWidth > 0) { "pixel array width $pixelArrayWidth is not usable" }
    return focalLengthMm / (physicalWidthMm / pixelArrayWidth)
}

/** 1/250 s, or the longest the camera allows if shorter, but never below its shortest. */
internal fun oisExposureNs(lowerNs: Long, upperNs: Long): Long = minOf(OIS_MAX_EXPOSURE_NS, upperNs).coerceAtLeast(lowerNs)

/** The ISO that would bring [signal] (measured at [currentIso]) to [targetSignal], within [lower]..[upper]; [upper] when there is no signal. */
internal fun isoForTarget(currentIso: Int, signal: Double, targetSignal: Double, lower: Int, upper: Int): Int {
    if (!(signal > 0.0)) return upper
    return (currentIso * targetSignal / signal).roundToLong().coerceIn(lower.toLong(), upper.toLong()).toInt()
}

/** The `ois` result: the PC compares the image shift with the gyro in each burst. */
internal fun oisResult(defaultBursts: List<String>, oisOnBursts: List<String>, focalLengthPx: Double): TestResult = TestResult(
    Verdict.INCONCLUSIVE,
    reason = AWAITING_PC_ANALYSIS,
    evidence = JsonObject(
        mapOf(
            "default" to JsonArray(defaultBursts.map { JsonPrimitive(it) }),
            "oisOnRequested" to JsonArray(oisOnBursts.map { JsonPrimitive(it) }),
            "focalLengthPx" to JsonPrimitive(focalLengthPx),
        ),
    ),
)

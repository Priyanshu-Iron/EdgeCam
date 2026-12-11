package com.edgecam.camera.probe.tests

import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import com.edgecam.core.probe.ProbeFailure
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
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

/**
 * Up to [count] bursts by [burst] (given its index), stopping at the first failure: the folders captured before it and
 * the failure, if any. Cancellation propagates.
 */
internal inline fun burstsCatching(count: Int, burst: (Int) -> String): Pair<List<String>, Exception?> {
    val folders = mutableListOf<String>()
    return try {
        for (i in 0 until count) folders += burst(i)
        folders to null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        folders to e
    }
}

/**
 * The `ois` result: the PC compares the image shift with the gyro in each burst. The verdict comes from the default
 * bursts, so a failure of the OIS-on request ([oisOnRequestedError]) is recorded in the evidence, not as the verdict.
 */
internal fun oisResult(
    defaultBursts: List<String>,
    oisOnBursts: List<String>,
    focalLengthPx: Double,
    oisOnRequestedError: Exception? = null,
): TestResult = TestResult(
    Verdict.INCONCLUSIVE,
    reason = AWAITING_PC_ANALYSIS,
    evidence = JsonObject(
        buildMap {
            put("default", JsonArray(defaultBursts.map { JsonPrimitive(it) }))
            put("oisOnRequested", JsonArray(oisOnBursts.map { JsonPrimitive(it) }))
            put("focalLengthPx", JsonPrimitive(focalLengthPx))
            if (oisOnRequestedError != null) {
                put(
                    "oisOnRequestedError",
                    JsonObject(
                        mapOf(
                            "code" to ((oisOnRequestedError as? ProbeFailure)?.code?.let { JsonPrimitive(it) } ?: JsonNull),
                            "message" to JsonPrimitive(failureDescription(oisOnRequestedError)),
                        ),
                    ),
                )
            }
        },
    ),
)

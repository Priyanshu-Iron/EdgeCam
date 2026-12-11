package com.edgecam.camera.calibration

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.util.Log
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.camera.probe.tests.PatchMeter
import com.edgecam.camera.probe.tests.TagRecorder
import com.edgecam.camera.probe.tests.longExposureFrameTimeNs
import com.edgecam.camera.probe.tests.longExposureSettings
import com.edgecam.camera.probe.tests.rawFormat
import com.edgecam.core.Verdict
import com.edgecam.core.calibration.CalibrationPlan
import com.edgecam.core.calibration.CalibrationRunJson
import com.edgecam.core.calibration.CalibrationSetRecord
import com.edgecam.core.calibration.ExposureRoute
import com.edgecam.core.calibration.ExposureSolver
import com.edgecam.core.calibration.PlannedSet
import com.edgecam.core.calibration.SetKind
import com.edgecam.core.calibration.SetStatus
import com.edgecam.core.stats.RawStats
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** The long exposure configuration calibration uses above the standard maximum (spec 5.2, D18). */
internal const val VENDOR_CONFIGURATION = "E"

/** Configuration E captures keep at most this many requests with the camera (the HAL fails 7 or more long ones; D18). */
internal const val E_REQUESTS_IN_FLIGHT = 4

/** Manifest `requested.extraTags` keys every calibration burst carries. */
internal const val TAG_ROUTE = "route"
internal const val TAG_CONFIGURATION = "configuration"
internal const val TAG_SET_KIND = "setKind"

private const val TAG = "EdgeCam"
private const val PATCH_PIXELS = 512
private const val FRAME_OVERHEAD_MS = 3_000L
private const val STEP_MARGIN_MS = 120_000L
private const val STEP_MIN_TIMEOUT_MS = 600_000L

/** From the saved longExposure evidence: the longest working exposure and whether configuration E is the route to it. */
internal data class LongExposureFacts(val longestWorkingNs: Long, val vendorRouteE: Boolean, val probed: Boolean)

/** Without a usable `maxWorkingExposureNs` only the standard route exists and the facts are "not probed". */
internal fun longExposureFacts(evidence: JsonObject?, standardMaxNs: Long): LongExposureFacts {
    val longest = (evidence?.get("maxWorkingExposureNs") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
        ?: return LongExposureFacts(standardMaxNs, vendorRouteE = false, probed = false)
    val best = (evidence["bestConfiguration"] as? JsonPrimitive)?.contentOrNull
    return LongExposureFacts(longest, vendorRouteE = best == VENDOR_CONFIGURATION, probed = true)
}

/** [sets] whose ISO is in [isoOverride] (all when null); the DARK_HQ set is kept regardless (its ISO is fixed by the plan). */
internal fun restrictIsos(sets: List<PlannedSet>, isoOverride: List<Int>?): List<PlannedSet> =
    if (isoOverride == null) sets else sets.filter { it.kind == SetKind.DARK_HQ || it.iso in isoOverride }

private val wire = Json { encodeDefaults = true }

internal fun wireName(kind: SetKind): String = wire.encodeToJsonElement(SetKind.serializer(), kind).jsonPrimitive.content
internal fun wireName(route: ExposureRoute): String = wire.encodeToJsonElement(ExposureRoute.serializer(), route).jsonPrimitive.content
internal fun wireName(status: SetStatus): String = wire.encodeToJsonElement(SetStatus.serializer(), status).jsonPrimitive.content

/**
 * The settings for one saved calibration set at [exposureNs]: manual, no preview, persist, frame duration equal to the
 * exposure, the set's hot pixel mode, no OIS request. Above [standardMaxNs] configuration E with at most
 * [E_REQUESTS_IN_FLIGHT] requests in flight; otherwise the default. The manifest records route, configuration and set kind.
 */
internal fun setCaptureSettings(
    cameraId: String,
    format: Int,
    set: PlannedSet,
    exposureNs: Long,
    standardMaxNs: Long,
    recorder: TagRecorder,
): CaptureSettings {
    val route = ExposureSolver.route(exposureNs, standardMaxNs)
    val base = CaptureSettings(
        cameraId = cameraId,
        frameCount = set.frames,
        format = format,
        manual = true,
        exposureTimeNs = exposureNs,
        iso = set.iso,
        frameDurationNs = exposureNs,
        hotPixelMode = set.hotPixelMode,
        withPreview = false,
        persist = true,
        extraTagsForManifest = mapOf(
            TAG_ROUTE to wireName(route),
            TAG_CONFIGURATION to if (route == ExposureRoute.VENDOR_E) VENDOR_CONFIGURATION else "none",
            TAG_SET_KIND to wireName(set.kind),
        ),
    )
    return when (route) {
        ExposureRoute.STANDARD -> base
        ExposureRoute.VENDOR_E ->
            longExposureSettings(VENDOR_CONFIGURATION, recorder, exposureNs, set.iso)(base).copy(maxRequestsInFlight = E_REQUESTS_IN_FLIGHT)
    }
}

/** Metering settings for [exposureNs]: unchanged on the standard route, configuration E with 4 in flight above it. */
internal fun meterConfigure(exposureNs: Long, iso: Int, standardMaxNs: Long, recorder: TagRecorder): CaptureSettings.() -> CaptureSettings =
    if (ExposureSolver.route(exposureNs, standardMaxNs) == ExposureRoute.STANDARD) {
        { this }
    } else {
        { longExposureSettings(VENDOR_CONFIGURATION, recorder, exposureNs, iso)(this).copy(maxRequestsInFlight = E_REQUESTS_IN_FLIGHT) }
    }

/** The time one frame at [exposureNs] takes on its route. */
internal fun setFrameTimeNs(exposureNs: Long, standardMaxNs: Long): Long =
    if (ExposureSolver.route(exposureNs, standardMaxNs) == ExposureRoute.VENDOR_E) {
        longExposureFrameTimeNs(VENDOR_CONFIGURATION, exposureNs)
    } else {
        exposureNs
    }

/** Spec 5.2: frames x (frame time + 3 s) + 120 s, at least 10 minutes. [frames] pairs a frame time with a frame count. */
internal fun stepTimeoutMs(frames: List<Pair<Long, Int>>): Long =
    maxOf(STEP_MIN_TIMEOUT_MS, frames.sumOf { (ns, n) -> n * (ns / 1_000_000 + FRAME_OVERHEAD_MS) } + STEP_MARGIN_MS)

/** `works` if there are sets and every one is ok or partial; otherwise inconclusive, with every set's status listed. */
internal fun stepVerdict(records: List<CalibrationSetRecord>): Pair<Verdict, String?> {
    if (records.isEmpty()) return Verdict.INCONCLUSIVE to "no sets planned"
    if (records.all { it.status == SetStatus.OK || it.status == SetStatus.PARTIAL }) return Verdict.WORKS to null
    return Verdict.INCONCLUSIVE to "set statuses: " + records.joinToString("; ") {
        "${wireName(it.kind)} ISO ${it.iso} ${it.exposureNs / 1_000_000} ms ${wireName(it.status)}"
    }
}

/** `CalibrationRunJson.setsEvidence(records)` plus the plan's facts; `"longExposure": "not probed"` without them. */
internal fun stepEvidence(
    records: List<CalibrationSetRecord>,
    isoMin: Int,
    isoMax: Int,
    standardMaxNs: Long,
    facts: LongExposureFacts,
    extra: Map<String, JsonElement> = emptyMap(),
): JsonObject {
    val fields = LinkedHashMap<String, JsonElement>(CalibrationRunJson.setsEvidence(records))
    fields["isoRange"] = JsonArray(listOf(JsonPrimitive(isoMin), JsonPrimitive(isoMax)))
    fields["standardMaxNs"] = JsonPrimitive(standardMaxNs)
    fields["longestWorkingNs"] = JsonPrimitive(facts.longestWorkingNs)
    fields["vendorRouteE"] = JsonPrimitive(facts.vendorRouteE)
    if (!facts.probed) fields["longExposure"] = JsonPrimitive("not probed")
    fields.putAll(extra)
    return JsonObject(fields)
}

internal const val REASON_NOT_METERED = "centre level not re-metered: no capture result"

/**
 * Spec 5.3 re-meter of the first saved frame. A frame is saved only with its capture result, so this meters the first
 * frame offered with one; [fraction] stays null when none had a result.
 */
internal class FirstSavedFrameLevel {
    var fraction: Double? = null
        private set

    fun offer(hasResult: Boolean, measure: () -> Double) {
        if (fraction == null && hasResult) fraction = measure()
    }
}

/**
 * The measured level to record and a note: with [meterFirstFrame] the metered level, or null with
 * [REASON_NOT_METERED] (never the prediction); otherwise [given].
 */
internal fun measuredFor(meterFirstFrame: Boolean, metered: Double?, given: Double?): Pair<Double?, String?> = when {
    !meterFirstFrame -> given to null
    metered != null -> metered to null
    else -> null to REASON_NOT_METERED
}

/** Signal above black as a fraction of the range white - black. */
internal fun fractionOfRange(signalDn: Double, blackDn: Double, whiteLevel: Int): Double = signalDn / (whiteLevel - blackDn)

/**
 * Captures one planned set with persist = true; returns its record. Retries once when fewer than MIN_FRAMES_KEPT frames
 * have DNGs (the first attempt's folder is deleted). A CameraFailure propagates. The route is derived from [exposureNs]
 * ([PlannedSet.route] is a placeholder for metered flats). [measuredFraction] is recorded as given unless
 * [meterFirstFrame], when the first saved frame's centre patch is recorded instead (spec 5.3: re-meter the first saved
 * frame), or null with [REASON_NOT_METERED] when no frame had a capture result.
 * Vendor tags rejected by the camera make the set failed. [recorder] collects tag acceptance for the step's evidence.
 */
internal suspend fun captureSet(
    env: ProbeEnvironment,
    cameraId: String,
    set: PlannedSet,
    exposureNs: Long,
    standardMaxNs: Long,
    measuredFraction: Double? = null,
    meterFirstFrame: Boolean = false,
    recorder: TagRecorder = TagRecorder(),
): CalibrationSetRecord {
    val format = rawFormat(env, cameraId)
    val characteristics = env.dumper.characteristics(cameraId)
    val meter = PatchMeter(env, cameraId)
    val route = ExposureSolver.route(exposureNs, standardMaxNs)

    suspend fun attempt(): Triple<java.io.File?, Int, Double?> {
        val settings = setCaptureSettings(cameraId, format, set, exposureNs, standardMaxNs, recorder)
        val level = FirstSavedFrameLevel()
        val onFrame: ((Int, com.edgecam.core.stats.RawFrame, android.hardware.camera2.TotalCaptureResult?) -> Unit)? =
            if (!meterFirstFrame) {
                null
            } else {
                { _, frame, result ->
                    level.offer(result != null) {
                        val r = checkNotNull(result)
                        val (x, y) = RawStats.centreOrigin(frame.width, frame.height, PATCH_PIXELS)
                        val planes = RawStats.patchPlanes(frame, x, y, PATCH_PIXELS, PATCH_PIXELS)
                        val blacks = meter.blackLevels(characteristics, r)
                        val white = r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
                            ?: checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)) { "no white level" }
                        val signal = planes.indices.sumOf { RawStats.mean(planes[it]) - blacks[it] } / planes.size
                        fractionOfRange(signal, blacks.average(), white)
                    }
                }
            }
        val burst = env.capturer.capture(settings, onFrame = onFrame)
        val saved = burst.manifest.frames.count { it.file != null }
        return Triple(burst.folder, saved, level.fraction)
    }

    var (folder, saved, fraction) = attempt()
    var retried = false
    if (saved < CalibrationPlan.MIN_FRAMES_KEPT && recorder.rejected.isEmpty()) {
        Log.w(TAG, "calibration set $set at $exposureNs ns: $saved frames saved, retrying once")
        folder?.deleteRecursively()
        val second = attempt()
        folder = second.first
        saved = second.second
        fraction = second.third
        retried = true
    }
    var status = CalibrationPlan.statusFor(set.frames, saved)
    var reason = when (status) {
        SetStatus.OK -> null
        SetStatus.PARTIAL -> "$saved of ${set.frames} frames saved"
        else -> "$saved of ${set.frames} frames saved" + if (retried) " after a retry" else ""
    }
    if (recorder.rejected.isNotEmpty()) {
        status = SetStatus.FAILED
        reason = "vendor tags rejected: ${recorder.rejected.joinToString()}"
    }
    val (measured, note) = measuredFor(meterFirstFrame, fraction, measuredFraction)
    if (note != null && saved > 0) reason = listOfNotNull(reason, note).joinToString("; ")
    val record = CalibrationSetRecord(
        kind = set.kind, iso = set.iso, exposureNs = exposureNs, route = route,
        targetFraction = set.targetFraction,
        measuredFraction = measured,
        hotPixelMode = set.hotPixelMode, folder = folder?.name, framesRequested = set.frames, framesSaved = saved,
        status = status, reason = reason,
    )
    Log.i(TAG, "calibration set: $record")
    return record
}

package com.edgecam.camera.probe.tests

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.util.Log
import android.util.Size
import com.edgecam.camera.CameraFailure
import com.edgecam.camera.CameraSessionController
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.RawStreamSpec
import com.edgecam.camera.VendorTags
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.TestResult
import com.edgecam.core.probe.ProbeFailure
import com.edgecam.core.probe.ProbeTest
import kotlinx.serialization.json.JsonObject

/**
 * Whether the camera delivers a full-resolution RAW stream that no stream configuration map advertises (spec 4.2).
 * Tries the routes in order until one delivers a frame of the candidate size, then saves two full-resolution frames
 * and two binned frames of the same scene at the same manual exposure and ISO, one burst each, for `fullres_check.py`.
 */
class FullResRawTest(private val env: ProbeEnvironment) : ProbeTest {
    override val name = ProbeTestNames.FULL_RES_RAW
    override val timeoutMs = 180_000L

    /** How an attempt configures its stream and requests. */
    private class Route(val format: Int, val maximumResolution: Boolean, val motCamera2: Boolean)

    override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
        awaitSetup(INSTRUCTION)
        val characteristics = env.dumper.characteristics(cameraId)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val maxResMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
        val advertised = RAW_FORMATS.flatMap { map?.getOutputSizes(it).orEmpty().toList() }.map { PixelSize(it.width, it.height) }
            .maxByOrNull { it.area }
        val maxResRawFormat = RAW_FORMATS.firstOrNull { !maxResMap?.getOutputSizes(it).isNullOrEmpty() }
        val listed = sizesFromFlatList(
            VendorTags.characteristic(characteristics, AVAILABLE_RAW_SIZES, IntArray::class.java)?.toList().orEmpty(),
        ) + RAW_FORMATS.flatMap { maxResMap?.getOutputSizes(it).orEmpty().toList() }.map { PixelSize(it.width, it.height) }
        val candidate = fullResCandidate(listed, advertised)
        Log.i(TAG, "fullResRaw: largest advertised $advertised, candidate $candidate from ${listed.distinct()}")
        if (candidate == null) return fullResResult(null, AttemptLog(emptyList()), null, null)

        val routes = mapOf(
            ATTEMPT_STANDARD_MAX_RES to Route(maxResRawFormat ?: ImageFormat.RAW_SENSOR, maximumResolution = true, motCamera2 = false),
            ATTEMPT_PLAIN_RAW16 to Route(ImageFormat.RAW_SENSOR, maximumResolution = false, motCamera2 = false),
            ATTEMPT_PLAIN_RAW10 to Route(ImageFormat.RAW10, maximumResolution = false, motCamera2 = false),
            ATTEMPT_MOT_RAW16 to Route(ImageFormat.RAW_SENSOR, maximumResolution = false, motCamera2 = true),
        )
        val log = runAttempts(attemptNames(maxResMapListsRaw = maxResRawFormat != null)) { attemptName ->
            val outcome = tryRoute(cameraId, candidate, routes.getValue(attemptName))
            Log.i(TAG, "fullResRaw attempt $attemptName: $outcome")
            outcome
        }
        val working = log.workingAttempt
        var bursts: BurstFolders? = null
        var captureFailure: String? = null
        if (working != null) {
            try {
                bursts = captureBursts(cameraId, candidate, routes.getValue(working))
            } catch (e: CameraFailure) {
                captureFailure = e.message
            } catch (e: ProbeFailure) {
                captureFailure = e.message
            } catch (e: IllegalArgumentException) {
                captureFailure = e.message
            }
        }
        val result = fullResResult(candidate, log, bursts, captureFailure)
        if (bursts != null) {
            // Saved here because the runner saves only this test's own result.
            env.profiles.saveTest(cameraId, ProbeTestNames.FULL_RES_RAW_DETAIL, fullResDetailResult(bursts))
        }
        Log.i(TAG, "fullResRaw: ${result.verdict} ${result.reason} ${JsonObject(result.evidence)}")
        return result
    }

    /** One session at the candidate size; works if a frame arrives within [ATTEMPT_TIMEOUT_MS]. The image is not read. */
    private suspend fun tryRoute(cameraId: String, candidate: PixelSize, route: Route): AttemptOutcome {
        val tags = if (route.motCamera2) listOf(MOT_CAMERA2) else emptyList()
        return try {
            CameraSessionController(env.context, cameraId).use { controller ->
                controller.open()
                controller.configure(
                    RawStreamSpec(route.format, candidate.width, candidate.height),
                    preview = null,
                    sessionParameters = { builder -> tags.forEach { it.applyTo(builder) } },
                    maximumResolution = route.maximumResolution,
                )
                var arrived = 0
                controller.captureBurstDetailed(
                    build = { _, builder ->
                        if (route.maximumResolution) {
                            builder.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                        }
                        tags.forEach { it.applyTo(builder) }
                    },
                    frameCount = 1,
                    timeoutMs = ATTEMPT_TIMEOUT_MS,
                    deliverPixels = false,
                ) { arrived++ }
                if (arrived > 0) AttemptOutcome(true, null, null) else AttemptOutcome(false, null, "no frame arrived")
            }
        } catch (e: CameraFailure) {
            AttemptOutcome(false, e.code, e.message)
        } catch (e: IllegalArgumentException) {
            AttemptOutcome(false, null, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Two full-resolution frames by [route], then two binned frames at the same manual exposure and ISO. One burst is live at a time. */
    private suspend fun captureBursts(cameraId: String, candidate: PixelSize, route: Route): BurstFolders {
        val characteristics = env.dumper.characteristics(cameraId)
        val isoRange = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)) { "no ISO range" }
        val exposureRange = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)) { "no exposure range" }
        val iso = isoRange.lower
        val exposureNs = meterExposureNs(cameraId, iso, exposureRange.lower, exposureRange.upper)
        Log.i(TAG, "fullResRaw bursts at $exposureNs ns, ISO $iso")
        val tags = if (route.motCamera2) listOf(MOT_CAMERA2) else emptyList()
        val fullSettings = CaptureSettings(
            cameraId = cameraId,
            frameCount = FRAMES,
            format = route.format,
            size = Size(candidate.width, candidate.height),
            manual = true,
            exposureTimeNs = exposureNs,
            iso = iso,
            frameDurationNs = exposureNs,
            withPreview = false,
            persist = true,
            sessionParameters = { builder -> tags.forEach { it.applyTo(builder) } },
            requestExtras = { builder -> tags.forEach { it.applyTo(builder) } },
            maximumResolution = route.maximumResolution,
            allowUnadvertisedSize = true,
        )
        val fullFolder = env.capturer.capture(fullSettings).folder ?: throw ProbeFailure(null, "full-resolution burst not saved")
        val binnedSettings = CaptureSettings(
            cameraId = cameraId,
            frameCount = FRAMES,
            format = rawFormat(env, cameraId),
            manual = true,
            exposureTimeNs = exposureNs,
            iso = iso,
            frameDurationNs = exposureNs,
            withPreview = false,
            persist = true,
        )
        val binnedFolder = env.capturer.capture(binnedSettings).folder ?: throw ProbeFailure(null, "binned burst not saved")
        return BurstFolders(fullFolder.name, binnedFolder.name)
    }

    /** Single-frame metering of the binned stream at [iso] until the patch is 30 to 50% of the range, as in the flat set of the ISP test. */
    private suspend fun meterExposureNs(cameraId: String, iso: Int, lowerNs: Long, upperNs: Long): Long {
        val meter = PatchMeter(env, cameraId)
        var exposureNs = METER_START_NS.coerceIn(lowerNs, upperNs)
        repeat(MAX_METERING_STEPS) {
            val reading = meter.read(exposureNs, iso, 1).single()
            val range = reading.whiteLevel - reading.blackLevels.average()
            val signal = meter.signal(reading)
            val next = nextFlatExposureNs(exposureNs, signal, FLAT_TARGET_FRACTION * range, lowerNs, upperNs)
            if (flatInRange(signal / range) || next == exposureNs) return exposureNs
            exposureNs = next
        }
        return exposureNs
    }

    private companion object {
        const val TAG = "EdgeCam"
        const val AVAILABLE_RAW_SIZES = "android.scaler.availableRawSizes"
        const val ATTEMPT_TIMEOUT_MS = 10_000L
        const val FRAMES = 2
        const val METER_START_NS = 10_000_000L
        const val MAX_METERING_STEPS = 4
        val RAW_FORMATS = listOf(ImageFormat.RAW_SENSOR, ImageFormat.RAW10)
        val MOT_CAMERA2 = TagSetting(VendorTags.MOTO_IS_MOTCAMERA2, Byte::class.javaObjectType, 1.toByte())
        const val INSTRUCTION = "Rest the phone so it cannot move, pointed at a scene with fine detail such as printed text or foliage."
    }
}

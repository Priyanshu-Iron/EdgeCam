package com.edgecam.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.util.Size
import android.view.Surface
import com.edgecam.core.BurstManifest
import com.edgecam.core.BurstStore
import com.edgecam.core.FrameEntry
import com.edgecam.core.FramePairing
import com.edgecam.core.GyroSample
import com.edgecam.core.ProfileStore
import com.edgecam.core.RequestedSettings
import com.edgecam.core.TemperatureSample
import com.edgecam.core.stats.RawFrame
import java.io.File
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

data class CaptureSettings(
    val cameraId: String,
    val frameCount: Int,
    val format: Int,
    val size: Size? = null, // null = largest size for the format
    val manual: Boolean = false,
    val exposureTimeNs: Long? = null,
    val iso: Int? = null,
    val frameDurationNs: Long? = null,
    val hotPixelMode: Int = CameraMetadata.HOT_PIXEL_MODE_OFF,
    val withPreview: Boolean = true,
    val persist: Boolean = true,
    val sessionParameters: (CaptureRequest.Builder) -> Unit = {},
    val requestExtras: (CaptureRequest.Builder) -> Unit = {},
    val extraTagsForManifest: Map<String, String> = emptyMap(),
    /** False leaves AE mode, exposure time, sensitivity and frame duration as the still-capture template has them. */
    val standardExposureControls: Boolean = true,
    /** The real time per frame when exposureTimeNs/frameDurationNs do not carry it (vendor exposure keys); widens the burst timeout. */
    val expectedFrameTimeNs: Long? = null,
    /** Sizes come from the maximum-resolution stream configuration map and the stream and requests use that sensor pixel mode. */
    val maximumResolution: Boolean = false,
    /** Accept a [size] that no stream configuration map lists (the full-resolution probe); the session may then fail to configure. */
    val allowUnadvertisedSize: Boolean = false,
    /** At most this many requests are with the camera at once (null: the whole burst is submitted together). */
    val maxRequestsInFlight: Int? = null,
)

data class CapturedBurst(val folder: File?, val manifest: BurstManifest)

class BurstCapturer(
    context: Context,
    private val gyro: GyroRecorder,
    private val thermal: ThermalMonitor,
    private val store: BurstStore,
) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(CameraManager::class.java)
    private val vendorCatalog by lazy {
        VendorTags.catalog(appContext).filter { info -> VENDOR_PREFIXES.any { info.name.startsWith(it) } }
    }

    /**
     * Runs the spec section 5 sequence. onFrame receives each frame with its capture result (null if the result is
     * missing); the frame is recycled when the callback returns. Throws CameraFailure or InsufficientSpaceException;
     * settings the camera does not advertise throw IllegalArgumentException before the camera is opened.
     * With persist = false and no onFrame the images are closed without being copied or unpacked; the frame entries
     * still carry timestamps and metadata.
     */
    suspend fun capture(
        settings: CaptureSettings,
        previewSurface: Surface? = null,
        onFrame: ((index: Int, frame: RawFrame, result: TotalCaptureResult?) -> Unit)? = null,
    ): CapturedBurst = withContext(Dispatchers.IO) {
        val startedMs = SystemClock.elapsedRealtime()
        require(settings.frameCount in 1..MAX_FRAMES) { "frameCount must be 1 to $MAX_FRAMES, was ${settings.frameCount}" }
        require(settings.format == ImageFormat.RAW_SENSOR || settings.format == ImageFormat.RAW10) {
            "format must be RAW_SENSOR or RAW10, was ${settings.format}"
        }
        require(settings.maxRequestsInFlight == null || settings.maxRequestsInFlight >= 1) {
            "maxRequestsInFlight must be at least 1, was ${settings.maxRequestsInFlight}"
        }
        require(!settings.manual || (settings.exposureTimeNs != null && settings.iso != null)) {
            "manual capture needs exposureTimeNs and iso"
        }
        val characteristics = manager.getCameraCharacteristics(settings.cameraId)
        val size = streamSize(characteristics, settings)
        val cfa = cfaName(characteristics)
        // When the HAL already applied lens shading to the RAW, a gain map in the DNG would make editors correct twice.
        // DngCreator embeds one whenever the result carries a shading map, so burst frames are shot with the map mode
        // off and every frame gets the map of the converged preview result instead.
        val shadingApplied = characteristics.get(CameraCharacteristics.SENSOR_INFO_LENS_SHADING_APPLIED) == true
        if (settings.persist) store.requireSpace(settings.frameCount, size.width.toLong() * size.height * 2)

        gyro.start()
        thermal.start()
        val ownTexture = if (settings.withPreview && previewSurface == null) {
            SurfaceTexture(false).apply { setDefaultBufferSize(OWN_PREVIEW_WIDTH, OWN_PREVIEW_HEIGHT) }
        } else {
            null
        }
        val ownSurface = ownTexture?.let { Surface(it) }
        val preview = if (settings.withPreview) previewSurface ?: ownSurface else null
        var folder: File? = null
        var converged = false
        try {
            val delivered = ConcurrentHashMap<Long, FrameRecord.Delivered>()
            val outcome = CameraSessionController(appContext, settings.cameraId).use { controller ->
                controller.open()
                controller.configure(
                    RawStreamSpec(settings.format, size.width, size.height), preview, settings.sessionParameters, settings.maximumResolution,
                )
                val convergence = controller.awaitConvergedOrLatest(if (settings.manual) MANUAL_CONVERGE_MS else AUTO_CONVERGE_MS)
                converged = convergence.converged
                val locked = lockedValues(settings, convergence.result)
                val previewShading = if (shadingApplied) {
                    convergence.result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { map ->
                        FloatArray(map.gainFactorCount).also { map.copyGainFactors(it, 0) }
                    }
                } else {
                    null
                }
                val timeoutMs = BURST_BASE_TIMEOUT_MS +
                    settings.frameCount * maxOf(locked.frameDurationNs ?: 0L, locked.exposureNs, settings.expectedFrameTimeNs ?: 0L) * 2 / 1_000_000
                val burstFolder = if (settings.persist) store.newBurstFolder(LocalDateTime.now()) else null
                folder = burstFolder
                controller.captureBurstDetailed(
                    build = { _, builder -> applyBurstControls(builder, settings, locked, shadingApplied) },
                    frameCount = settings.frameCount,
                    timeoutMs = timeoutMs,
                    deliverPixels = settings.persist || onFrame != null,
                    maxInFlight = settings.maxRequestsInFlight,
                ) { frame ->
                    val index = delivered.size
                    val result = frame.result
                    if (onFrame != null) onFrame(index, checkNotNull(frame.frame), result)
                    var file: String? = null
                    var shading: String? = null
                    if (burstFolder != null && result != null) {
                        val dng = store.frameFile(burstFolder, index)
                        DngWriter.writePixels(dng, characteristics, result, size, checkNotNull(frame.pixels))
                        file = dng.name
                        shading = if (shadingApplied) {
                            previewShading?.let { store.writeShading(burstFolder, index, it) }
                        } else {
                            result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { map ->
                                val gains = FloatArray(map.gainFactorCount)
                                map.copyGainFactors(gains, 0)
                                store.writeShading(burstFolder, index, gains)
                            }
                        }
                    }
                    delivered[frame.timestampNs] = FrameRecord.Delivered(file, shading)
                }
            }
            val frames = buildFrames(characteristics, delivered, outcome)
            val manifest = BurstManifest(
                appVersion = appVersion(),
                model = Build.MODEL,
                buildFingerprint = Build.FINGERPRINT,
                cameraId = settings.cameraId,
                captureFormat = if (settings.format == ImageFormat.RAW10) "RAW10" else "RAW16",
                width = size.width,
                height = size.height,
                cfa = cfa,
                requested = RequestedSettings(
                    frameCount = settings.frameCount,
                    manual = settings.manual,
                    exposureTimeNs = settings.exposureTimeNs,
                    iso = settings.iso,
                    frameDurationNs = settings.frameDurationNs,
                    hotPixelMode = settings.hotPixelMode,
                    extraTags = settings.extraTagsForManifest + (CONVERGED_TAG to converged.toString()),
                ),
                profileGeneratedAt = profileGeneratedAt(),
                frames = frames,
                gyro = gyroWindow(frames),
                temperatures = temperatureWindow(frames),
            )
            folder?.let { store.writeManifest(it, manifest) }
            Log.i(TAG, "burst of ${settings.frameCount} on camera ${settings.cameraId}: ${folder?.name ?: "not saved"}, " +
                "${SystemClock.elapsedRealtime() - startedMs} ms from capture call to manifest, " +
                "dropped ${outcome.metadata.droppedFrameCount}, failed ${outcome.metadata.failedTimestampsNs.size}")
            CapturedBurst(folder, manifest)
        } catch (e: Throwable) {
            // A burst without its manifest is not usable; do not leave half of it behind.
            folder?.deleteRecursively()
            throw e
        } finally {
            ownSurface?.release()
            ownTexture?.release()
        }
    }

    private sealed interface FrameRecord {
        data class Delivered(val file: String?, val shadingFile: String?) : FrameRecord
        data object Dropped : FrameRecord
    }

    /**
     * The values every burst frame is captured with: entered (manual) or preview (auto) exposure and ISO, preview colour
     * and focus. The preview result is the converged one, or the latest one if 3A did not settle in time.
     */
    private class LockedValues(
        val exposureNs: Long,
        val iso: Int,
        val frameDurationNs: Long?,
        val gains: RggbChannelVector?,
        val transform: ColorSpaceTransform?,
        val focusDistance: Float?,
    )

    private fun lockedValues(settings: CaptureSettings, preview: TotalCaptureResult): LockedValues =
        LockedValues(
            exposureNs = settings.exposureTimeNs.takeIf { settings.manual }
                ?: checkNotNull(preview.get(CaptureResult.SENSOR_EXPOSURE_TIME)) { "preview result has no exposure time" },
            iso = settings.iso.takeIf { settings.manual }
                ?: checkNotNull(preview.get(CaptureResult.SENSOR_SENSITIVITY)) { "preview result has no sensitivity" },
            frameDurationNs = settings.frameDurationNs ?: preview.get(CaptureResult.SENSOR_FRAME_DURATION),
            gains = preview.get(CaptureResult.COLOR_CORRECTION_GAINS),
            transform = preview.get(CaptureResult.COLOR_CORRECTION_TRANSFORM),
            focusDistance = preview.get(CaptureResult.LENS_FOCUS_DISTANCE),
        )

    private fun applyBurstControls(builder: CaptureRequest.Builder, settings: CaptureSettings, locked: LockedValues, shadingApplied: Boolean) {
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
        builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        builder.set(CaptureRequest.HOT_PIXEL_MODE, settings.hotPixelMode)
        builder.set(
            CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
            if (shadingApplied) CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_OFF else CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON,
        )
        builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        if (settings.maximumResolution) {
            builder.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
        }

        if (settings.standardExposureControls) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, locked.exposureNs)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, locked.iso)
            locked.frameDurationNs?.let { builder.set(CaptureRequest.SENSOR_FRAME_DURATION, it) }
        }

        if (locked.gains != null && locked.transform != null) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, locked.gains)
            builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, locked.transform)
        }
        locked.focusDistance?.let {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
        settings.requestExtras(builder)
    }

    private fun buildFrames(
        characteristics: CameraCharacteristics,
        delivered: Map<Long, FrameRecord.Delivered>,
        outcome: BurstOutcome,
    ): List<FrameEntry> {
        val records: List<Pair<Long, FrameRecord>> =
            delivered.entries.map { it.key to it.value } + outcome.droppedTimestampsNs.map { it to FrameRecord.Dropped }
        val results: List<Pair<Long, TotalCaptureResult?>> =
            outcome.metadata.results.mapNotNull { r -> r.get(CaptureResult.SENSOR_TIMESTAMP)?.let { it to r } } +
                outcome.metadata.failedTimestampsNs.map { it to null }
        val blackLevel = characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { pattern ->
            IntArray(4).also { pattern.copyTo(it, 0) }.toList()
        }
        val whiteLevel = characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
        var readableVendorTags: List<VendorTagInfo>? = null
        return FramePairing.pair(records, results).map { paired ->
            val record = paired.frame
            val r = paired.result
            val vendorTags = r?.let { result ->
                val catalog = readableVendorTags ?: vendorCatalog
                VendorTags.resultTagsByName(result, catalog, VENDOR_PREFIXES).also { found ->
                    if (readableVendorTags == null) readableVendorTags = catalog.filter { it.name in found }
                }
            }.orEmpty()
            FrameEntry(
                file = (record as? FrameRecord.Delivered)?.file,
                complete = record is FrameRecord.Delivered && r != null,
                dropped = record is FrameRecord.Dropped,
                sensorTimestampNs = paired.timestampNs,
                exposureTimeNs = r?.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                iso = r?.get(CaptureResult.SENSOR_SENSITIVITY),
                frameDurationNs = r?.get(CaptureResult.SENSOR_FRAME_DURATION),
                focusDistanceDioptres = r?.get(CaptureResult.LENS_FOCUS_DISTANCE),
                lensState = r?.get(CaptureResult.LENS_STATE),
                noiseProfile = r?.get(CaptureResult.SENSOR_NOISE_PROFILE)?.flatMap { listOf(it.first, it.second) },
                blackLevel = blackLevel,
                dynamicBlackLevel = r?.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.toList(),
                whiteLevel = whiteLevel,
                dynamicWhiteLevel = r?.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL),
                colorGains = r?.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let {
                    listOf(it.red, it.greenEven, it.greenOdd, it.blue)
                },
                colorTransform = r?.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { transform ->
                    arrayOfNulls<Rational>(9).also { transform.copyElements(it, 0) }.map { it!!.toFloat() }
                },
                neutralPoint = r?.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.map { it.toFloat() },
                shadingFile = (record as? FrameRecord.Delivered)?.shadingFile,
                rollingShutterSkewNs = r?.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
                aeState = r?.get(CaptureResult.CONTROL_AE_STATE),
                awbState = r?.get(CaptureResult.CONTROL_AWB_STATE),
                afState = r?.get(CaptureResult.CONTROL_AF_STATE),
                oisMode = r?.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE),
                vendorTags = vendorTags,
            )
        }
    }

    /** Waits until the gyro has reported 0.5 s past the last frame (at most 1 s), then takes 0.5 s either side of the burst. */
    private suspend fun gyroWindow(frames: List<FrameEntry>): List<GyroSample> {
        if (frames.isEmpty()) return emptyList()
        val from = frames.first().sensorTimestampNs - SENSOR_MARGIN_NS
        val to = frames.last().sensorTimestampNs + SENSOR_MARGIN_NS
        val waitStartedMs = SystemClock.elapsedRealtime()
        while ((gyro.latestTimestampNs() ?: Long.MIN_VALUE) < to &&
            SystemClock.elapsedRealtime() - waitStartedMs < GYRO_WAIT_MS
        ) {
            delay(GYRO_POLL_MS)
        }
        return gyro.samples(from, to)
    }

    /** Temperatures for the gyro window, widened by one sampling period when the window holds none. */
    private fun temperatureWindow(frames: List<FrameEntry>): List<TemperatureSample> {
        if (frames.isEmpty()) return emptyList()
        val from = frames.first().sensorTimestampNs - SENSOR_MARGIN_NS
        val to = frames.last().sensorTimestampNs + SENSOR_MARGIN_NS
        return thermal.samples(from, to).ifEmpty { thermal.samples(from - THERMAL_PERIOD_NS, to) }
    }

    private fun appVersion(): String =
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName ?: "unknown"

    private fun profileGeneratedAt(): String? {
        val dir = appContext.getExternalFilesDir(null) ?: return null
        return try {
            ProfileStore(dir).load()?.generatedAt
        } catch (e: Exception) {
            Log.w(TAG, "Device profile unreadable, manifest has no profile timestamp: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private companion object {
        const val TAG = "EdgeCam"
        const val MAX_FRAMES = 30
        const val OWN_PREVIEW_WIDTH = 1920
        const val OWN_PREVIEW_HEIGHT = 1080
        const val BURST_BASE_TIMEOUT_MS = 5_000L

        /** Auto mode takes exposure and ISO from the preview, so it waits longer for 3A than manual mode, which takes only colour and focus. */
        const val AUTO_CONVERGE_MS = 5_000L
        const val MANUAL_CONVERGE_MS = 2_000L

        /** RequestedSettings.extraTags key recording whether 3A settled before the burst ("true" or "false"). */
        const val CONVERGED_TAG = "converged"
        const val SENSOR_MARGIN_NS = 500_000_000L
        const val GYRO_WAIT_MS = 1_000L
        const val GYRO_POLL_MS = 10L
        const val THERMAL_PERIOD_NS = 1_000_000_000L
        val VENDOR_PREFIXES = listOf("com.lenovo.moto.", "org.codeaurora.qcamera3.", "org.quic.camera")

        /**
         * The requested size if listed (or if [CaptureSettings.allowUnadvertisedSize]), else the largest listed.
         * Throws IllegalArgumentException if not advertised.
         */
        fun streamSize(characteristics: CameraCharacteristics, settings: CaptureSettings): Size {
            val key = if (settings.maximumResolution) {
                CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION
            } else {
                CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
            }
            val sizes = characteristics.get(key)?.getOutputSizes(settings.format).orEmpty()
            val requested = settings.size
            if (requested != null && settings.allowUnadvertisedSize) return requested
            require(sizes.isNotEmpty()) { "camera ${settings.cameraId} does not advertise format ${settings.format}" }
            requested ?: return sizes.maxBy { it.width.toLong() * it.height }
            require(requested in sizes) {
                "camera ${settings.cameraId} does not advertise ${requested.width}x${requested.height} for format ${settings.format}"
            }
            return requested
        }

        fun cfaName(characteristics: CameraCharacteristics): String =
            when (val cfa = characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
                else -> throw IllegalStateException("colour filter arrangement $cfa is not a Bayer pattern this app supports")
            }
    }
}

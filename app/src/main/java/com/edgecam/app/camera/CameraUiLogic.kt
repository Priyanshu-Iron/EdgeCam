package com.edgecam.app.camera

import com.edgecam.core.night.NightPlan
import com.edgecam.core.night.BurstStyle
import com.edgecam.app.ui.Darkroom
import com.edgecam.app.ui.GreyCard
import com.edgecam.app.ui.NightDeck
import java.util.Locale
import kotlin.math.roundToLong
import com.edgecam.core.hdr.HdrPlan
import com.edgecam.core.hdr.HdrSettings
import com.edgecam.core.hdr.Orientation
import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.jobs.JobState

enum class CaptureMode(val label: String, val style: BurstStyle? = null) {
    HDR("HDR"), NIGHT("Night", BurstStyle.NIGHT), SUPER_RES("Super Res", BurstStyle.SUPER_RES),
    ASTRO("Astro", BurstStyle.ASTRO);

    /** The controls' look: a grey card by day, black at night, safelight red under the stars. */
    val palette get() = when (this) {
        HDR, SUPER_RES -> GreyCard
        NIGHT -> NightDeck
        ASTRO -> Darkroom
    }
    val supportsRaw get() = this == HDR || this == NIGHT
    fun adjacent(delta: Int) = entries[(ordinal + delta).coerceIn(0, entries.lastIndex)]
}

object NightLabels {
    fun exposure(ns: Long) = if (ns < 1_000_000_000L) "1/${(1e9 / ns).roundToLong()} s"
        else String.format(Locale.ROOT, "%.1f s", ns / 1e9)
    fun countdown(ns: Long) = String.format(Locale.ROOT, "%.1f s", kotlin.math.ceil(ns / 1e8) / 10)
    fun plan(p: NightPlan) = "${p.frames} frames at ${exposure(p.frame.exposureNs)}"
}

sealed interface ShutterState {
    data object Ready : ShutterState
    data object Capturing : ShutterState
    data class Blocked(val reason: String) : ShutterState
    data class Unavailable(val message: String) : ShutterState
}

sealed interface ThumbState {
    data object None : ThumbState
    data class Processing(val count: Int) : ThumbState
    data class Done(val uri: String) : ThumbState
    data class Failed(val message: String) : ThumbState
}

data class CameraUiState(
    val shutter: ShutterState,
    val chips: List<String>,
    val thumbnail: ThumbState,
    val planLabel: String,
    val iconRotation: Int,
    val keepRaw: Boolean,
    val lensLabels: List<String>,
    val mode: CaptureMode = CaptureMode.HDR,
    val countdown: String? = null,
    val captureFraction: Float? = null,
    val duration: String? = null,
    /** Frames in the next photo, null until metered; [longFrame] adds the long HDR exposure. */
    val frames: Int? = null,
    val longFrame: Boolean = false,
) {
    /** The one line next to the plan: what to do now, else the first status and how many more there are. */
    val notice: String?
        get() = when {
            shutter == ShutterState.Capturing && mode.style != null -> "Hold still"
            shutter == ShutterState.Blocked(CameraUiLogic.PROCESSING_PREVIOUS) -> CameraUiLogic.PROCESSING_PREVIOUS
            chips.size > 1 -> "${chips[0]} (+${chips.size - 1})"
            else -> chips.firstOrNull()
        }
}

sealed interface CameraEvent {
    data class Opened(val calibrated: Boolean) : CameraEvent
    data class OpenFailed(val message: String) : CameraEvent
    data class ModeChanged(val mode: CaptureMode) : CameraEvent
    data class NightPlanChanged(val plan: NightPlan) : CameraEvent
    data class CaptureProgress(val received: Int, val total: Int, val remainingNs: Long) : CameraEvent
    data class PlanChanged(val plan: HdrPlan) : CameraEvent
    data class ShutterReady(val ready: Boolean) : CameraEvent
    data object ShutterPressed : CameraEvent
    data object ShotCaptured : CameraEvent
    data class ShotFailed(val message: String) : CameraEvent
    data class JobsChanged(val active: Int, val lastDoneUri: String?, val lastFailed: String?) : CameraEvent
    data class Thermal(val status: Int) : CameraEvent
    data class OrientationChanged(val degrees: Int) : CameraEvent

    /** The saved settings (base frames for the plan label, RAW pill). */
    data class SettingsChanged(val settings: HdrSettings) : CameraEvent

    /** Lens toggle labels, main camera first; empty or one entry hides the toggle. */
    data class LensesChanged(val labels: List<String>) : CameraEvent

    /**
     * The `calibration` outcome of the newest finished job of the camera in use (null when there is none): "none" or
     * "refused: ..." mean the last photo was processed uncalibrated (spec D19 and 11), so the chip shows.
     */
    data class CalibrationOutcome(val calibration: String?) : CameraEvent

    /** The session is closing or being reconfigured (lens switch, pool rebuild, background): no shot can be taken. */
    data object Closed : CameraEvent
}

/**
 * The camera screen's state machine (spec section 8), pure Kotlin. The view model feeds it camera, pool, job, thermal
 * and orientation events; the screen draws [state].
 */
class CameraUiLogic(initial: CameraUiState = INITIAL) {
    var state: CameraUiState = initial
        private set

    private var shutterReady = true
    private var sessionOpen = true
    /** Set at Opened until the camera's first ShutterReady(true): the ring is still filling (final review m3). */
    private var warming = false
    private var openUncalibrated = false
    private var jobUncalibrated = false
    private var night: NightPlan? = null
    private var plan: HdrPlan? = null
    private var baseFrames = HdrSettings().baseFrames
    private var hot = false
    private var lastPhotoFailed = false
    private var lastDoneUri: String? = null

    /** Returns true when the event should start a capture (only ShutterPressed in Ready). */
    fun on(event: CameraEvent): Boolean {
        var startCapture = false
        when (event) {
            is CameraEvent.Opened -> {
                sessionOpen = true
                // A new session's ring starts empty: not Ready until its first shutterReady (a press would fail).
                shutterReady = false
                warming = true
                openUncalibrated = !event.calibrated
                if (state.shutter != ShutterState.Capturing) setShutter(idleShutter())
            }
            is CameraEvent.OpenFailed -> {
                sessionOpen = false
                resetSession()
                setShutter(ShutterState.Unavailable(event.message))
            }
            CameraEvent.Closed -> {
                sessionOpen = false
                resetSession()
                val s = state.shutter
                if (s != ShutterState.Capturing && s !is ShutterState.Unavailable) setShutter(CLOSED)
            }
            is CameraEvent.ModeChanged -> {
                plan = null
                night = null
                shutterReady = false
                state = state.copy(mode = event.mode, duration = null)
                setShutter(ShutterState.Blocked("Switching mode"))
            }
            is CameraEvent.NightPlanChanged -> if (state.mode.style == event.plan.style) {
                night = event.plan
                state = state.copy(duration = NightLabels.countdown(event.plan.captureNs))
            }
            is CameraEvent.CaptureProgress -> if (state.mode.style != null && state.shutter == ShutterState.Capturing) {
                state = state.copy(countdown = NightLabels.countdown(event.remainingNs),
                    captureFraction = event.received.toFloat() / event.total)
            }
            is CameraEvent.PlanChanged -> if (state.mode == CaptureMode.HDR) plan = event.plan
            is CameraEvent.ShutterReady -> {
                shutterReady = event.ready
                if (event.ready) warming = false
                val s = state.shutter
                if (sessionOpen && !event.ready && s == ShutterState.Ready) setShutter(idleShutter())
                if (sessionOpen && event.ready && s is ShutterState.Blocked) setShutter(ShutterState.Ready)
            }
            is CameraEvent.CalibrationOutcome -> jobUncalibrated = isUncalibrated(event.calibration)
            CameraEvent.ShutterPressed -> if (state.shutter == ShutterState.Ready) {
                setShutter(ShutterState.Capturing)
                startCapture = true
            }
            CameraEvent.ShotCaptured -> if (state.shutter == ShutterState.Capturing) setShutter(idleShutter())
            is CameraEvent.ShotFailed -> {
                if (state.shutter == ShutterState.Capturing) setShutter(idleShutter())
                lastPhotoFailed = true
            }
            is CameraEvent.JobsChanged -> {
                if (event.lastFailed != null) {
                    lastPhotoFailed = true
                } else if (event.lastDoneUri != null && event.lastDoneUri != lastDoneUri) {
                    lastPhotoFailed = false
                }
                lastDoneUri = event.lastDoneUri
                state = state.copy(
                    thumbnail = when {
                        event.active > 0 -> ThumbState.Processing(event.active)
                        event.lastDoneUri != null -> ThumbState.Done(event.lastDoneUri)
                        event.lastFailed != null -> ThumbState.Failed(event.lastFailed)
                        else -> ThumbState.None
                    },
                )
            }
            is CameraEvent.Thermal -> hot = event.status >= THERMAL_STATUS_SEVERE
            is CameraEvent.OrientationChanged ->
                state = state.copy(iconRotation = Orientation.iconRotation(event.degrees))
            is CameraEvent.SettingsChanged -> {
                baseFrames = event.settings.baseFrames
                state = state.copy(keepRaw = event.settings.keepRaw)
            }
            is CameraEvent.LensesChanged -> state = state.copy(lensLabels = event.labels)
        }
        state = state.copy(
            chips = chips(),
            planLabel = planLabel(),
            frames = if (state.mode == CaptureMode.HDR) baseFrames else night?.frames,
            longFrame = state.mode == CaptureMode.HDR && plan?.long != null,
        )
        return startCapture
    }

    /** What the shutter shows when no capture is in flight. */
    private fun idleShutter(): ShutterState = when {
        !sessionOpen -> CLOSED
        shutterReady -> ShutterState.Ready
        warming -> CLOSED
        else -> BLOCKED
    }

    /** M5: chips about a session (its plan and its calibration load) end with it. */
    private fun resetSession() {
        warming = false
        plan = null
        night = null
        state = state.copy(duration = null, countdown = null, captureFraction = null)
        openUncalibrated = false
    }

    private fun setShutter(s: ShutterState) {
        state = state.copy(shutter = s, countdown = null, captureFraction = null)
    }

    private fun chips(): List<String> = buildList {
        if (openUncalibrated || jobUncalibrated) add("Uncalibrated")
        if (state.mode == CaptureMode.ASTRO) add(if (night?.tripod == true) "Tripod, focus at infinity" else "Use a tripod")
        if (state.mode == CaptureMode.SUPER_RES) add("2x, hold steady")
        if (state.mode == CaptureMode.NIGHT && night?.tripod == true) add("On a tripod")
        if (night?.motionLimited == true && night?.tripod != true) add("Motion, shorter frames")
        if (night?.exposureLimited == true) add("Very dark scene")
        if (night?.viewfinderDarker == true || plan?.viewfinderDarker == true) add("Photo will be brighter")
        if (plan?.exposureLimited == true) add("Very dark scene")
        if (hot) add("Phone is hot")
        if (lastPhotoFailed) add("Last photo failed")
    }

    private fun planLabel(): String = when (state.mode) {
        CaptureMode.HDR -> "$baseFrames frames" + if (plan?.long != null) " + 1 long" else ""
        else -> night?.let(NightLabels::plan) ?: "Measuring light"
    }

    companion object {
        const val PROCESSING_PREVIOUS = "Processing previous photo"
        const val OPENING = "Opening camera"
        private val BLOCKED = ShutterState.Blocked(PROCESSING_PREVIOUS)
        private val CLOSED = ShutterState.Blocked(OPENING)

        /** A job's `calibration` outcome that means the photo was processed uncalibrated. */
        fun isUncalibrated(calibration: String?): Boolean =
            calibration != null && (calibration == "none" || calibration.startsWith("refused"))

        /**
         * The `calibration` of the newest finished job of [cameraId] in [jobs] (newest first), or null. Jobs created at
         * or before [baselineMs] are ignored (final review T13): after a calibrated open, an older uncalibrated photo
         * no longer keeps the chip on.
         */
        fun calibrationOutcome(jobs: List<JobRecord>, cameraId: String?, baselineMs: Long? = null): String? = jobs.firstOrNull {
            it.cameraId == cameraId && (it.state == JobState.DONE || it.state == JobState.FAILED) && it.calibration != null &&
                (baselineMs == null || it.createdAtMs > baselineMs)
        }?.calibration

        /**
         * The baseline for [calibrationOutcome] at a camera open: when the calibration store [loaded], the newest job's
         * createdAtMs or [openMs], whichever is later (jobs may not be read yet); null (no baseline) when it did not.
         */
        fun calibrationBaseline(jobs: List<JobRecord>, openMs: Long, loaded: Boolean): Long? =
            if (!loaded) null else maxOf(openMs, jobs.maxOfOrNull { it.createdAtMs } ?: Long.MIN_VALUE)

        /** PowerManager.THERMAL_STATUS_SEVERE, repeated so this file stays plain JVM. */
        const val THERMAL_STATUS_SEVERE = 3

        val INITIAL = CameraUiState(
            shutter = ShutterState.Ready,
            chips = emptyList(),
            thumbnail = ThumbState.None,
            planLabel = "${HdrSettings().baseFrames} frames",
            frames = HdrSettings().baseFrames,
            iconRotation = 0,
            keepRaw = false,
            lensLabels = emptyList(),
        )

        /**
         * A tap at ([u], [v]) in 0..1 of the portrait viewfinder to 0..1 of the sensor's active array, for a sensor
         * mounted at [sensorOrientation] degrees (the image is shown rotated clockwise by that much).
         */
        fun viewToSensor(u: Float, v: Float, sensorOrientation: Int): Pair<Float, Float> =
            when (Math.floorMod(sensorOrientation, 360)) {
                90 -> v to 1f - u
                180 -> 1f - u to 1f - v
                270 -> 1f - v to u
                else -> u to v
            }

        /**
         * [jobs] newest first (ProcessingHub.jobs). lastDoneUri: the newest done job's photo; lastFailed: the error of
         * the newest finished job when it failed, else null.
         */
        fun jobsEvent(jobs: List<JobRecord>): CameraEvent.JobsChanged {
            val active = jobs.count { it.state == JobState.QUEUED || it.state == JobState.RUNNING }
            val done = jobs.firstOrNull { it.state == JobState.DONE && it.outputUri != null }
            val newestFinished = jobs.firstOrNull { it.state == JobState.DONE || it.state == JobState.FAILED }
            val failed = newestFinished?.takeIf { it.state == JobState.FAILED }?.let { it.error ?: "failed" }
            return CameraEvent.JobsChanged(active, done?.outputUri, failed)
        }
    }
}

/** The developer Processing tab's text for one job record (spec 10); every honesty field is spelled out. */
object JobSummary {
    fun lines(r: JobRecord): List<String> = buildList {
        add("${r.jobId}  ${r.state.name.lowercase()}  ${r.hotPath}")
        val shutter = r.timings.shutterNs
        val saved = r.timings.savedNs
        if (shutter != null && saved != null) add("shutter to saved ${(saved - shutter) / 1_000_000} ms")
        val ready = r.timings.shutterReadyNs
        if (shutter != null && ready != null) add("shutter to shutter ${(ready - shutter) / 1_000_000} ms")
        when (r.ultraHdr) {
            true -> add("Ultra HDR")
            false -> add("not Ultra HDR (SDR JPEG)")
            null -> {}
        }
        r.calibration?.let { add(if (it == "none") "calibration: none (uncalibrated)" else "calibration: $it") }
        r.framesUsed?.let { n ->
            add(
                when (r.longFrame) {
                    true -> "frames used: $n, long frame fused"
                    false -> "frames used: $n, no long frame"
                    null -> "frames used: $n"
                },
            )
        }
        r.warnings.forEach { add("warning: $it") }
        r.error?.let { add("error: $it") }
    }
}

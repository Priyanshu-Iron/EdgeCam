package com.edgecam.app.camera

import android.app.Application
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureResult
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.edgecam.app.CameraGate
import com.edgecam.app.TunedOverlay
import com.edgecam.camera.CameraRoles
import com.edgecam.camera.CharacteristicsDumper
import com.edgecam.camera.hdr.HdrBurstWriter
import com.edgecam.camera.hdr.HdrCameraState
import com.edgecam.camera.hdr.Shot
import com.edgecam.camera.hdr.ZslHdrCamera
import com.edgecam.core.BurstManifestJson
import com.edgecam.core.BurstStore
import com.edgecam.core.ProfileStore
import com.edgecam.core.night.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import com.edgecam.core.calibration.CalibrationLoad
import com.edgecam.core.calibration.CalibrationStore
import com.edgecam.core.color.DngColor
import com.edgecam.core.hdr.FramePool
import com.edgecam.core.hdr.HdrParams
import com.edgecam.core.hdr.HdrSettings
import com.edgecam.core.hdr.HdrSettingsStore
import com.edgecam.core.hdr.HotPath
import com.edgecam.core.hdr.Orientation
import com.edgecam.core.hdr.ZoomLabel
import com.edgecam.core.jobs.JobInput
import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.jobs.JobState
import com.edgecam.core.jobs.JobStore
import com.edgecam.core.jobs.JobTimings
import com.edgecam.processing.ProcessingHub
import com.edgecam.processing.ShotInput
import java.io.File
import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns the HDR camera session of the camera screen: the [FramePool] (`2 * baseFrames + 1` RAW buffers, rebuilt when
 * baseFrames or the RAW size changes), the [ZslHdrCamera] and the [CameraUiLogic]. While the session is open it holds
 * [CameraGate.mutex]; its registered cancel closes the session (the activity cancels on ON_STOP, the gear closes it
 * before the developer screen opens). Every open and close runs under [control], and closing uses
 * [ZslHdrCamera.closeAsync], so the main thread never blocks on the camera.
 */
class CameraViewModel(application: Application) : AndroidViewModel(application) {
    private val context = application.applicationContext
    private val filesDir: File = context.getExternalFilesDir(null) ?: context.filesDir
    private val manager = context.getSystemService(CameraManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val prefs = context.getSharedPreferences("edgecam_ui", 0)
    private val nightStore = NightSettingsStore(filesDir)
    @Volatile private var nightSettings = NightSettings()
    @Volatile private var mode = CaptureMode.entries.firstOrNull { it.name == prefs.getString("mode", null) } ?: CaptureMode.HDR
    private val settingsStore = HdrSettingsStore(filesDir)
    private val calibrationStore = CalibrationStore(File(filesDir, "calibration/store"), File(filesDir, "calibration/incoming"))
    private val burstStore = BurstStore(File(filesDir, "hdr-inputs"))
    private val jobIds = JobStore(File(filesDir, "jobs"))

    private val logic = CameraUiLogic()
    private val _ui = MutableStateFlow(logic.state)
    val ui: StateFlow<CameraUiState> = _ui.asStateFlow()

    private val _lensIndex = MutableStateFlow(0)
    /** Index into the lens labels of the camera in use (0 = main). */
    val lensIndex: StateFlow<Int> = _lensIndex.asStateFlow()

    private val _sensorOrientation = MutableStateFlow(90)
    val sensorOrientation: StateFlow<Int> = _sensorOrientation.asStateFlow()

    private val _lastPhotoUri = MutableStateFlow<String?>(null)
    /** The newest saved photo (for the thumbnail), also while newer jobs run. */
    val lastPhotoUri: StateFlow<String?> = _lastPhotoUri.asStateFlow()

    /** Drives the shutter button pulse on accepted captures. */
    private val _shutterMoments = MutableStateFlow(0)
    val shutterMoments: StateFlow<Int> = _shutterMoments.asStateFlow()

    // Session state; written only under [control]. Volatile where it is also read outside it (capture, focus, jobs).
    private val control = Mutex()
    @Volatile private var lensIds: List<String> = emptyList()
    @Volatile private var pool: FramePool? = null
    @Volatile private var camera: ZslHdrCamera? = null
    @Volatile private var settings = HdrSettings()
    @Volatile private var opened = false
    private var holdsGate = false
    @Volatile private var calibrationDir: String? = null
    /** Jobs created at or before this are ignored by the chip (set at a calibrated open, else null; T13). */
    @Volatile private var calibrationBaselineMs: Long? = null
    @Volatile private var cameraId: String? = null
    private var sessionJobs: List<Job> = emptyList()

    /** Set when an open or a running session failed; no automatic reopen until the next resume or [retry] (M2). */
    @Volatile private var failed = false

    // Inputs from the screen.
    @Volatile private var texture: SurfaceTexture? = null
    @Volatile private var wanted = false
    private var surface: Surface? = null
    private var openedTexture: SurfaceTexture? = null
    private val pendingReleases = mutableListOf<() -> Unit>()

    @Volatile private var deviceOrientation = 0
    private val pendingReadyJob = AtomicReference<String?>(null)
    @Volatile private var readySinceNs = 0L

    @Volatile private var hub: ProcessingHub? = null
    @Volatile private var latestJobs: List<JobRecord> = emptyList()

    private val orientationListener = object : OrientationEventListener(context) {
        private var lastQuadrant = -1

        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return
            deviceOrientation = orientation
            val q = Orientation.roundToQuadrant(orientation)
            if (q != lastQuadrant) {
                lastQuadrant = q
                send(CameraEvent.OrientationChanged(orientation))
            }
        }
    }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { send(CameraEvent.Thermal(it)) }

    init {
        send(CameraEvent.ModeChanged(mode))
        CameraGate.registerCancel(OWNER) { setActive(false) }
        send(CameraEvent.Closed)
        power?.let {
            send(CameraEvent.Thermal(it.currentThermalStatus))
            it.addThermalStatusListener(context.mainExecutor, thermalListener)
        }
        viewModelScope.launch(Dispatchers.Default) {
            val loaded = withContext(Dispatchers.IO) { settingsStore.load() }
            send(CameraEvent.SettingsChanged(loaded))
            try {
                val roles = CameraRoles.resolve(CharacteristicsDumper(manager))
                control.withLock {
                    lensIds = listOfNotNull(roles.main, roles.ultrawide)
                }
                send(CameraEvent.LensesChanged(lensLabels(lensIds)))
            } catch (e: Exception) {
                send(CameraEvent.OpenFailed("Could not find the cameras: ${e.message ?: e.javaClass.simpleName}"))
            }
            reconcile()
        }
        viewModelScope.launch(Dispatchers.Default) {
            // ProcessingHub.get reads the job store from disk (recovery), so not on the main thread.
            val h = ProcessingHub.get(context)
            hub = h
            h.jobs.collect { jobs ->
                latestJobs = jobs
                val event = CameraUiLogic.jobsEvent(jobs)
                _lastPhotoUri.value = event.lastDoneUri
                send(event)
                sendCalibrationOutcome()
            }
        }
    }

    private fun send(event: CameraEvent): Boolean = synchronized(logic) {
        val start = logic.on(event)
        _ui.value = logic.state
        start
    }

    /** D19: the newest finished job of the camera in use says whether its photo was processed uncalibrated. */
    private fun sendCalibrationOutcome() {
        send(CameraEvent.CalibrationOutcome(CameraUiLogic.calibrationOutcome(latestJobs, cameraId, calibrationBaselineMs)))
    }

    /** True when a shutter press would start a capture now (the volume keys pass through otherwise). */
    fun canShoot(): Boolean = _ui.value.shutter == ShutterState.Ready

    /** Lens toggle labels with [ZoomLabel] against the main camera ("1x", "0.7x"). */
    private fun lensLabels(ids: List<String>): List<String> {
        if (ids.size < 2) return emptyList()
        fun optics(id: String): Pair<Float, Float>? {
            val c = manager.getCameraCharacteristics(id)
            val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: return null
            val width = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: return null
            return focal to width
        }
        val main = optics(ids[0]) ?: return emptyList()
        return ids.map { id ->
            val o = optics(id) ?: return emptyList()
            ZoomLabel.label(o.first, o.second, main.first, main.second)
        }
    }

    /** The screen's viewfinder texture (null when it is destroyed; [onReleased] runs once the camera has let go). */
    fun setTexture(t: SurfaceTexture?, onReleased: () -> Unit = {}) {
        val old = texture
        texture = t
        if (old != null && old !== t) synchronized(pendingReleases) { pendingReleases += onReleased }
        reconcile()
    }

    /** True while the camera screen is showing and the activity is started. */
    fun setActive(active: Boolean) {
        if (active && !wanted) failed = false // a resume retries a failed camera
        wanted = active
        reconcile()
    }

    /** Clears a failure and tries to open the camera again (the Unavailable message's tap action). */
    fun retry() {
        failed = false
        reconcile()
    }

    fun switchMode(next: CaptureMode) {
        viewModelScope.launch(Dispatchers.Default) {
            control.withLock {
                if (mode == next || ui.value.shutter == ShutterState.Capturing) return@launch
                if (opened) closeLocked()
                mode = next
                prefs.edit().putString("mode", mode.name).apply()
                send(CameraEvent.ModeChanged(mode))
                failed = false
            }
            reconcile()
        }
    }

    fun switchLens() {
        if (ui.value.shutter == ShutterState.Capturing) return
        viewModelScope.launch(Dispatchers.Default) {
            control.withLock {
                if (lensIds.size < 2) return@withLock
                _lensIndex.value = (_lensIndex.value + 1) % lensIds.size
                if (opened) closeLocked()
            }
            reconcile()
        }
    }

    fun toggleRaw() {
        if (ui.value.shutter == ShutterState.Capturing) return
        if (!mode.supportsRaw) return
        if (mode == CaptureMode.NIGHT) {
            viewModelScope.launch(Dispatchers.Default) {
                control.withLock {
                    nightSettings = withContext(Dispatchers.IO) {
                        nightStore.load().let { it.copy(keepRaw = !it.keepRaw) }.also(nightStore::save)
                    }
                    if (mode == CaptureMode.NIGHT) send(CameraEvent.SettingsChanged(settings.copy(keepRaw = nightSettings.keepRaw)))
                }
            }
            return
        }
        viewModelScope.launch(Dispatchers.Default) {
            control.withLock {
                settings = withContext(Dispatchers.IO) {
                    val next = settingsStore.load().let { it.copy(keepRaw = !it.keepRaw) }
                    settingsStore.save(next)
                    next
                }
                send(CameraEvent.SettingsChanged(settings))
            }
        }
    }

    fun focusAt(u: Float, v: Float) {
        val cam = camera ?: return
        if (mode == CaptureMode.ASTRO || ui.value.shutter == ShutterState.Capturing) return
        val scale = if (mode == CaptureMode.SUPER_RES) 0.5f else 1f
        val (x, y) = CameraUiLogic.viewToSensor(0.5f + (u - 0.5f) * scale, 0.5f + (v - 0.5f) * scale, _sensorOrientation.value)
        viewModelScope.launch(Dispatchers.Default) {
            try {
                cam.focusAt(x, y)
            } catch (e: Exception) {
                Log.w(TAG, "focus failed: ${e.message}")
            }
        }
    }

    /** Returns true when a capture started; false when the shutter is not Ready (the screen gives REJECT haptics). */
    fun onShutter(): Boolean {
        if (!send(CameraEvent.ShutterPressed)) return false
        _shutterMoments.value++
        viewModelScope.launch(Dispatchers.Default) { capture() }
        return true
    }

    private fun reconcile() {
        viewModelScope.launch(Dispatchers.Default) {
            control.withLock {
                val t = texture
                val want = wanted && t != null && lensIds.isNotEmpty()
                if (opened && (!want || openedTexture !== t)) closeLocked()
                // A replaced or destroyed texture is never the open one any more, so it can go now.
                runPendingReleases()
                if (want && !opened && !failed) openLocked(t!!)
            }
        }
    }

    private fun runPendingReleases() {
        val todo = synchronized(pendingReleases) { pendingReleases.toList().also { pendingReleases.clear() } }
        todo.forEach { it() }
    }

    private suspend fun openLocked(t: SurfaceTexture) {
        // Wait for a developer tool still holding the camera; give up as soon as the screen no longer wants it.
        while (!holdsGate) {
            if (CameraGate.mutex.tryLock(OWNER)) {
                holdsGate = true
            } else {
                if (!wanted || texture !== t) return
                send(CameraEvent.OpenFailed("The camera is in use by a developer tool"))
                delay(GATE_RETRY_MS)
            }
        }
        val id = lensIds[_lensIndex.value.coerceIn(0, lensIds.size - 1)]
        try {
            settings = withContext(Dispatchers.IO) { settingsStore.load() }
            nightSettings = withContext(Dispatchers.IO) { nightStore.load() }
            val night = nightSettings.takeIf { mode.style != null }
            send(CameraEvent.SettingsChanged(settings.copy(keepRaw = mode.supportsRaw && (night?.keepRaw ?: settings.keepRaw))))
            val c = manager.getCameraCharacteristics(id)
            _sensorOrientation.value = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val raw = ZslHdrCamera.rawSize(c) ?: throw NoRawException()
            val bytes = raw.width * raw.height * 2
            val capacity = PoolSizing.capacity(settings.baseFrames, nightSettings.maxFrames)
            val p = pool
            if (p == null || p.capacity != capacity || p.bufferBytes != bytes) {
                camera = null
                pool = null // Lets the old pool go (shots still in flight keep their own buffers).
                pool = FramePool(capacity, bytes)
            }
            val profile = if (night != null) withContext(Dispatchers.IO) { ProfileStore(filesDir).load() } else null
            camera = ZslHdrCamera(context, pool!!, nightSettings = night, profile = profile, style = mode.style ?: BurstStyle.NIGHT)
            val load = withContext(Dispatchers.IO) { calibrationStore.load(id) }
            calibrationDir = if (load is CalibrationLoad.Loaded) File(filesDir, "calibration/store/$id").path else null
            calibrationBaselineMs = CameraUiLogic.calibrationBaseline(
                latestJobs, System.currentTimeMillis(), loaded = load is CalibrationLoad.Loaded,
            )

            val preview = ZslHdrCamera.previewSize(c)
            t.setDefaultBufferSize(preview.width, preview.height)
            val s = Surface(t)
            surface = s
            val cam = camera!!
            cam.open(id, s, settings)
            opened = true
            openedTexture = t
            cameraId = id
            send(CameraEvent.Opened(calibrated = calibrationDir != null))
            sendCalibrationOutcome()
            orientationListener.enable()
            sessionJobs = listOf(
                viewModelScope.launch(Dispatchers.Default) {
                    cam.state.collect { st ->
                        when (st) {
                            is HdrCameraState.NightPreview -> send(CameraEvent.NightPlanChanged(st.plan))
                            is HdrCameraState.Capturing -> send(CameraEvent.CaptureProgress(st.received, st.total, st.remainingNs))
                            is HdrCameraState.Previewing -> send(CameraEvent.PlanChanged(st.plan))
                            is HdrCameraState.Failed -> {
                                send(CameraEvent.OpenFailed(st.message))
                                onSessionFailed(cam)
                            }
                            HdrCameraState.Closed -> {}
                        }
                    }
                },
                viewModelScope.launch(Dispatchers.Default) {
                    cam.shutterReady.collect { ready ->
                        if (ready) {
                            readySinceNs = SystemClock.elapsedRealtimeNanos()
                            pendingReadyJob.getAndSet(null)?.let { hub?.recordShutterReady(it, readySinceNs) }
                        }
                        send(CameraEvent.ShutterReady(ready))
                    }
                },
            )
        } catch (e: CancellationException) {
            closeLocked()
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "open failed", e)
            val message = if (e is NoRawException) ZslHdrCamera.NO_RAW_STREAM else (e.message ?: e.javaClass.simpleName)
            failed = true
            closeLocked()
            send(CameraEvent.OpenFailed(message))
        }
    }

    /** M2: a running session failed; close it (releasing the gate) and wait for a resume or [retry]. */
    private fun onSessionFailed(cam: ZslHdrCamera) {
        viewModelScope.launch(Dispatchers.Default) {
            control.withLock {
                if (opened && camera === cam) {
                    failed = true
                    closeLocked()
                }
            }
        }
    }

    private suspend fun closeLocked() {
        send(CameraEvent.Closed)
        sessionJobs.forEach { it.cancel() }
        sessionJobs.forEach { it.join() }
        sessionJobs = emptyList()
        orientationListener.disable()
        camera?.closeAsync()
        surface?.release()
        surface = null
        openedTexture = null
        opened = false
        if (holdsGate) {
            holdsGate = false
            CameraGate.mutex.unlock(OWNER)
        }
    }

    private suspend fun capture() {
        val cam = camera
        val s = settings
        val ns = nightSettings
        val dir = calibrationDir
        if (cam == null) {
            send(CameraEvent.ShotFailed("camera is not open"))
            return
        }
        val shot = try {
            cam.shoot(deviceOrientation)
        } catch (e: CancellationException) {
            send(CameraEvent.ShotFailed("cancelled"))
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "shot failed", e)
            send(CameraEvent.ShotFailed(e.message ?: e.javaClass.simpleName))
            return
        }
        send(CameraEvent.ShotCaptured)
        // Ownership of the shot's pooled buffers is single-path (final review m4): submit releases them on a failure
        // before the hand-over, and after it the hub (memory) or the burst writer (folder) does. Nothing here
        // releases the shot once the job is queued.
        val jobId = try {
            submit(shot, s, ns, dir)
        } catch (e: CancellationException) {
            send(CameraEvent.ShotFailed("cancelled"))
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "submit failed", e)
            send(CameraEvent.ShotFailed(e.message ?: e.javaClass.simpleName))
            return
        }
        try {
            // Spec 7 shutterReadyNs: when the pool can cover another shot after this one.
            if (cam.shutterReady.value && readySinceNs >= shot.shutterNs) {
                hub?.recordShutterReady(jobId, readySinceNs)
            } else {
                pendingReadyJob.set(jobId)
                if (cam.shutterReady.value) pendingReadyJob.getAndSet(null)?.let {
                    hub?.recordShutterReady(it, SystemClock.elapsedRealtimeNanos())
                }
            }
        } catch (e: Exception) {
            // The job is queued and owns the frames; a timing that could not be written is only a missing field.
            Log.w(TAG, "shutterReadyNs not recorded", e)
        }
    }

    /**
     * Builds the job record and hands the shot to processing (memory or burst folder). Returns the job id.
     * Buffer ownership: any failure before the hand-over releases [shot] here; [ProcessingHub.submitMemory] releases
     * the input if enqueueing fails, and the folder path releases it in the writer's finally.
     */
    private suspend fun submit(shot: Shot, s: HdrSettings, ns: NightSettings, dir: String?): String {
        val night = shot.plan as? NightPlan
        val raw = if (night != null) night.style == BurstStyle.NIGHT && ns.keepRaw else s.keepRaw
        val keep = if (night != null) ns.keepInputBurst else s.keepInputBurst
        val folderPath = s.hotPath == HotPath.FOLDER || keep
        val h: ProcessingHub
        var record: JobRecord
        val input: ShotInput?
        try {
            h = hub ?: withContext(Dispatchers.IO) { ProcessingHub.get(context) }.also { hub = it }
            val nowMs = System.currentTimeMillis()
            val newestBase = shot.frames.lastOrNull { it.payload.entry.bracketRole != "long" } ?: shot.frames.last()
            val result = newestBase.payload.result
            val untuned = JobRecord(
                jobId = withContext(Dispatchers.IO) { jobIds.newJobId(nowMs) },
                createdAtMs = nowMs,
                state = JobState.QUEUED,
                cameraId = shot.cameraId,
                input = JobInput("memory"),
                hotPath = if (folderPath) "folder" else "memory",
                mode = night?.style?.jobMode ?: "hdr",
                nightPlan = night?.let { Json.encodeToJsonElement(it) },
                paramsJson = if (night != null) night.style.params(ns, Build.VERSION.SDK_INT >= 34)
                    else HdrParams.paramsJson(s, raw, Build.VERSION.SDK_INT >= 34),
                rotationDegrees = shot.rotationDegrees,
                keepRaw = raw,
                keepInputBurst = keep,
                calibrationDir = dir,
                fNumber = result.get(CaptureResult.LENS_APERTURE)?.toDouble(),
                focalLengthMm = result.get(CaptureResult.LENS_FOCAL_LENGTH)?.toDouble(),
                ringFps = shot.ringFps,
                warnings = shot.warnings,
                timings = JobTimings(shutterNs = shot.shutterNs, longFrameNs = shot.longFrameNs, framesReadyNs = shot.framesReadyNs),
            )
            record = withContext(Dispatchers.IO) { TunedOverlay.get(context).apply(untuned, ns) }
            input = if (folderPath) null else ShotInput(
                manifestJson = BurstManifestJson.encode(shot.manifest),
                colorJson = DngColor.toJson(shot.color),
                frames = shot.frames.map { it.buffer },
                shutterNs = shot.shutterNs,
                releaseFrames = shot::release,
            )
        } catch (t: Throwable) {
            shot.release()
            throw t
        }
        if (input != null) {
            h.submitMemory(input, record) // from here the hub owns the frames (released by it if enqueueing fails)
        } else {
            val folder = withContext(Dispatchers.IO) {
                try {
                    HdrBurstWriter.write(shot, burstStore, LocalDateTime.now())
                } finally {
                    shot.release()
                }
            }
            record = record.copy(
                input = JobInput("folder", folder.path),
                timings = record.timings.copy(burstWrittenNs = SystemClock.elapsedRealtimeNanos()),
            )
            h.submitFolder(record)
        }
        return record.jobId
    }

    override fun onCleared() {
        CameraGate.unregister(OWNER)
        power?.removeThermalStatusListener(thermalListener)
        orientationListener.disable()
        // viewModelScope is gone: close on a plain thread (close() blocks), never on the main thread.
        val cam = camera
        val gate = holdsGate
        val s = surface
        thread(name = "EdgeCamCameraClose") {
            cam?.close()
            s?.release()
            if (gate) runCatching { CameraGate.mutex.unlock(OWNER) }
        }
    }

    private class NoRawException : Exception(ZslHdrCamera.NO_RAW_STREAM)

    companion object {
        private const val TAG = "EdgeCamCamera"
        private const val OWNER = "camera"
        private const val GATE_RETRY_MS = 500L
    }
}

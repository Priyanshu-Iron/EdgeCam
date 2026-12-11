package com.edgecam.app

import android.app.Application
import android.hardware.camera2.CameraManager
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.edgecam.camera.BurstCapturer
import com.edgecam.camera.CameraRoles
import com.edgecam.camera.CharacteristicsDumper
import com.edgecam.camera.GyroRecorder
import com.edgecam.camera.Roles
import com.edgecam.camera.ThermalMonitor
import com.edgecam.camera.VendorTags
import com.edgecam.camera.calibration.CalibrationSteps
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.camera.probe.RunSequencer
import com.edgecam.core.BurstStore
import com.edgecam.core.ProfileStore
import com.edgecam.core.calibration.CalibrationLoad
import com.edgecam.core.calibration.CalibrationRunOutcome
import com.edgecam.core.calibration.CalibrationRunStore
import com.edgecam.core.calibration.CalibrationStore
import com.edgecam.core.probe.ProbeRunner
import com.edgecam.core.probe.ProbeState
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

enum class CalibrationSession(val id: String, val flows: List<String>) {
    DARK("dark", CalibrationSteps.DARK_SESSION),
    FLAT("flat", CalibrationSteps.FLAT_SESSION),
}

/** What the Calibrate tab shows for one camera: import outcomes first, then the stored calibration. */
class CalibrationView(val importNotes: List<Pair<String, String>>, val stored: List<Pair<String, String>>)

/**
 * Owns the calibration run so a rotation does not cancel it; [cancelRun] is called (through [CameraGate]) when the app
 * is backgrounded. The camera mutex is [CameraGate.mutex], shared with the Probe and Capture tabs.
 */
class CalibrationViewModel(application: Application) : AndroidViewModel(application) {
    private val context = application.applicationContext
    private val filesDir = checkNotNull(context.getExternalFilesDir(null)) { "No external files directory" }
    private val calibrationDir = File(filesDir, "calibration")
    private val runsRoot = File(calibrationDir, "runs")
    private val refreshMutex = Mutex()

    private val dumper = CharacteristicsDumper(context.getSystemService(CameraManager::class.java), VendorTags.catalog(context))
    private val thermal = ThermalMonitor(context)
    private val gyro = GyroRecorder(context)
    private val env = ProbeEnvironment(
        context, dumper, BurstCapturer(context, gyro, thermal, BurstStore(File(calibrationDir, "bursts"))), gyro, thermal,
        ProfileStore(filesDir),
    )
    private val store = CalibrationStore(File(calibrationDir, "store"), File(calibrationDir, "incoming"))

    private val _roles = MutableStateFlow<Roles?>(null)
    val roles: StateFlow<Roles?> = _roles.asStateFlow()
    private val _state = MutableStateFlow<ProbeState>(ProbeState.Idle)
    val state: StateFlow<ProbeState> = _state.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()
    private val _view = MutableStateFlow<CalibrationView?>(null)
    val view: StateFlow<CalibrationView?> = _view.asStateFlow()
    private val _outcome = MutableStateFlow<CalibrationRunOutcome?>(null)
    /** Each flow's verdict after a run stops, read from the run manifest; null before any run. */
    val outcome: StateFlow<CalibrationRunOutcome?> = _outcome.asStateFlow()
    private val _canContinue = MutableStateFlow(false)
    val canContinue: StateFlow<Boolean> = _canContinue.asStateFlow()

    private class RunHandle {
        @Volatile var runner: ProbeRunner? = null
    }

    private val sequencer = RunSequencer<RunHandle>(viewModelScope)

    /** True from the moment a run is started until its cleanup has finished. */
    val running: StateFlow<Boolean> = sequencer.running

    init {
        CameraGate.registerCancel(OWNER) { cancelRun() }
        viewModelScope.launch { running.collect { CameraGate.setRunning(OWNER, it) } }
        viewModelScope.launch(Dispatchers.Default) {
            try {
                _roles.value = CameraRoles.resolve(dumper)
            } catch (e: Exception) {
                _error.value = "Could not find the cameras: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    /**
     * Runs when the tab opens and when the camera changes: imports anything in incoming/ (every outcome that is not
     * Loaded is shown above the stored card), then loads [cameraId]'s stored calibration.
     */
    fun refresh(cameraId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            // One import at a time: quick tab reopens must not import the same incoming folder concurrently.
            refreshMutex.withLock {
            _error.value = null
            try {
                val notes = store.importIncoming().filterValues { it !is CalibrationLoad.Loaded }
                    .flatMap { (id, load) -> CalibrationStore.summary(id, load, incoming = true).map { (label, text) -> "Incoming $id: $label" to text } }
                _view.value = CalibrationView(notes, CalibrationStore.summary(cameraId, store.load(cameraId)))
                _canContinue.value = unfinished(cameraId) != null
            } catch (e: Exception) {
                _error.value = "Could not read calibration: ${e.message ?: e.javaClass.simpleName}"
            }
            }
        }
    }

    /** Starts a new run of [session] on [cameraId]. */
    fun startNew(cameraId: String, session: CalibrationSession) {
        _error.value = null
        _outcome.value = null
        launchRun(cameraId, session) {
            CalibrationRunStore.create(
                runsRoot, LocalDateTime.now(), cameraId, appVersion(), Build.MODEL, Build.FINGERPRINT, session.id,
            )
        }
    }

    /** Resumes the newest unfinished run of either session, in the session recorded in its manifest. */
    fun continueRun(cameraId: String) {
        _error.value = null
        _outcome.value = null
        val run = unfinished(cameraId) ?: return
        val session = CalibrationSession.entries.first { it.id == run.manifest().session }
        launchRun(cameraId, session) { run }
    }

    private fun unfinished(cameraId: String): CalibrationRunStore? =
        CalibrationRunStore.latestUnfinished(
            runsRoot, cameraId, CalibrationSession.entries.associate { it.id to it.flows.toSet() },
        )

    private fun launchRun(cameraId: String, session: CalibrationSession, openRun: () -> CalibrationRunStore) {
        sequencer.start(RunHandle(), cleanup = { handle ->
            handle.runner = null
            gyro.stop()
            thermal.stop()
        }) { handle ->
            withContext(Dispatchers.IO) {
                CameraGate.mutex.withLock {
                    gyro.start()
                    thermal.start()
                    try {
                        val run = openRun()
                        val steps = CalibrationSteps.forSession(CalibrationSteps.forRun(env, run), run, session.flows)
                        val newRunner = ProbeRunner(steps, run, thermal.severe)
                        handle.runner = newRunner
                        val mirror = launch { newRunner.state.collect { _state.value = it } }
                        try {
                            newRunner.runAll(cameraId, resume = true)
                            if (newRunner.state.value is ProbeState.Done) {
                                _outcome.value = CalibrationRunOutcome.of(run.manifest(), session.flows)
                            }
                        } finally {
                            mirror.cancel()
                            if (sequencer.handle === handle) _state.value = newRunner.state.value
                        }
                    } catch (e: CancellationException) {
                        if (sequencer.handle === handle) _state.value = ProbeState.Idle
                        throw e
                    } catch (e: Exception) {
                        if (sequencer.handle === handle) {
                            _error.value = "Calibration failed: ${e.message ?: e.javaClass.simpleName}"
                            _state.value = ProbeState.Idle
                        }
                    }
                }
            }
            _canContinue.value = unfinished(cameraId) != null
        }
    }

    fun confirmSetup() {
        sequencer.handle?.runner?.confirmSetup()
    }

    /** Cancels the run in progress, if any. The running step saves no result. */
    fun cancelRun() {
        sequencer.cancel()
    }

    private fun appVersion(): String = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"

    override fun onCleared() {
        CameraGate.unregister(OWNER)
        gyro.stop()
        thermal.stop()
    }

    private companion object {
        const val OWNER = "calibration"
    }
}

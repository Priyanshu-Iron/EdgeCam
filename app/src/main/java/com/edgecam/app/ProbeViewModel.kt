package com.edgecam.app

import android.app.Application
import android.hardware.camera2.CameraManager
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.edgecam.camera.AdvertisedProfile
import com.edgecam.camera.BurstCapturer
import com.edgecam.camera.CameraRoles
import com.edgecam.camera.CharacteristicsDumper
import com.edgecam.camera.GyroRecorder
import com.edgecam.camera.Roles
import com.edgecam.camera.ThermalMonitor
import com.edgecam.camera.VendorTags
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.camera.probe.ProbeTests
import com.edgecam.camera.probe.RunSequencer
import com.edgecam.core.BurstStore
import com.edgecam.core.DeviceProfileJson
import com.edgecam.core.ProfileStore
import com.edgecam.core.TestResult
import com.edgecam.core.probe.ProbeRunner
import com.edgecam.core.probe.ProbeState
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Owns the probe run so a rotation does not cancel it. The run is cancelled with [cancelRun] when the app is
 * backgrounded; a cancelled test saves no verdict, and a later run with resume = true carries on.
 */
class ProbeViewModel(application: Application) : AndroidViewModel(application) {
    private val context = application.applicationContext
    private val filesDir = checkNotNull(context.getExternalFilesDir(null)) { "No external files directory" }

    val dumper = CharacteristicsDumper(context.getSystemService(CameraManager::class.java), VendorTags.catalog(context))
    val thermal = ThermalMonitor(context)
    private val gyro = GyroRecorder(context)
    val store = ProfileStore(filesDir)
    private val env = ProbeEnvironment(
        context, dumper, BurstCapturer(context, gyro, thermal, BurstStore(File(filesDir, "bursts"))), gyro, thermal, store,
    )

    private val _roles = MutableStateFlow<Roles?>(null)
    val roles: StateFlow<Roles?> = _roles.asStateFlow()
    private val _state = MutableStateFlow<ProbeState>(ProbeState.Idle)
    val state: StateFlow<ProbeState> = _state.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** One probe run; [runner] exists while the run's tests are running. */
    private class RunHandle {
        @Volatile var runner: ProbeRunner? = null
    }

    private val sequencer = RunSequencer<RunHandle>(viewModelScope)

    /** Held by whoever has the camera open (a probe or calibration run, the Capture tab's preview or a burst); see [CameraGate]. */
    val cameraMutex: Mutex get() = CameraGate.mutex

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

    /** Saved results of [cameraId] and whether the saved profile is from another system build. Blocking. */
    fun saved(cameraId: String): Pair<Map<String, TestResult>, Boolean> {
        val profile = store.load() ?: return emptyMap<String, TestResult>() to false
        return profile.cameras[cameraId]?.tests.orEmpty() to DeviceProfileJson.needsReprobe(profile, Build.FINGERPRINT)
    }

    /**
     * Runs every test for [cameraId]; with [resume] the ones already saved are skipped. A run started while another is
     * still unwinding waits until that one has finished and the camera is free.
     */
    fun start(cameraId: String, resume: Boolean) {
        val roles = _roles.value ?: return
        _error.value = null
        sequencer.start(RunHandle(), cleanup = { handle ->
            handle.runner = null
            gyro.stop()
            thermal.stop()
        }) { handle ->
            withContext(Dispatchers.IO) {
                cameraMutex.withLock {
                    gyro.start()
                    thermal.start()
                    try {
                        val profile = store.load()
                        if (profile == null || DeviceProfileJson.needsReprobe(profile, Build.FINGERPRINT)) {
                            store.save(AdvertisedProfile.build(dumper, appVersion(), profile, thermal.probeSources()))
                        }
                        val newRunner = ProbeRunner(ProbeTests.forCamera(env, cameraId, roles), store, thermal.severe)
                        handle.runner = newRunner
                        val mirror = launch { newRunner.state.collect { _state.value = it } }
                        try {
                            newRunner.runAll(cameraId, resume)
                        } finally {
                            mirror.cancel()
                            if (sequencer.handle === handle) _state.value = newRunner.state.value
                        }
                    } catch (e: CancellationException) {
                        if (sequencer.handle === handle) _state.value = ProbeState.Idle
                        throw e
                    } catch (e: Exception) {
                        if (sequencer.handle === handle) {
                            _error.value = "Probe failed: ${e.message ?: e.javaClass.simpleName}"
                            _state.value = ProbeState.Idle
                        }
                    }
                }
            }
        }
    }

    fun confirmSetup() {
        sequencer.handle?.runner?.confirmSetup()
    }

    /** Cancels the run in progress, if any. The running test saves no verdict. */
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
        const val OWNER = "probe"
    }
}

package com.edgecam.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.edgecam.app.camera.CameraScreen
import com.edgecam.app.camera.CameraViewModel
import com.edgecam.app.ui.EdgeCamTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    // Created here so each registers with CameraGate before any screen shows.
    private val probe: ProbeViewModel by viewModels()
    private val calibration: CalibrationViewModel by viewModels()
    private val camera: CameraViewModel by viewModels()

    /** The camera opens first; the gear shows the developer screen (Probe, Capture, Calibrate, Processing). */
    private var showDeveloper by mutableStateOf(false)
    private var volumeShutterHeld = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showDeveloper = savedInstanceState?.getBoolean(KEY_DEVELOPER) ?: false
        // Creates the app-specific external files directory so adb can reach it.
        getExternalFilesDir(null)
        // Touch the view models now so each has registered its cancel hook with CameraGate.
        listOf<Any>(probe, calibration, camera)
        // Observed here, not in a screen, so it holds whichever screen is showing. A backgrounded app loses the camera,
        // which would be recorded as a hardware verdict; a rotation keeps the run. The camera screen's cancel closes
        // its session.
        lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP && !isChangingConfigurations) CameraGate.cancelAll()
            },
        )
        lifecycleScope.launch {
            CameraGate.busy.collect { running ->
                if (running) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
        setContent {
            LaunchedEffect(showDeveloper) {
                if (showDeveloper) {
                    enableEdgeToEdge()
                } else {
                    enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
                }
            }
            PermissionGate {
                if (showDeveloper) {
                    DeveloperScreen(onBack = { showDeveloper = false })
                } else {
                    EdgeCamTheme {
                        CameraScreen(vm = camera, onOpenDeveloper = { showDeveloper = true })
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_DEVELOPER, showDeveloper)
    }

    /**
     * Spec 8: the volume keys also trigger the shutter, but only on the camera screen with the viewfinder open and the
     * shutter Ready; otherwise they change the volume as usual.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val volumeKey = keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (volumeKey && event.repeatCount > 0 && volumeShutterHeld) return true // a held key shoots once
        volumeShutterHeld = false
        if (volumeKey && !showDeveloper && hasCameraPermission() && camera.canShoot()) {
            volumeShutterHeld = camera.onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun hasCameraPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val KEY_DEVELOPER = "developer"
    }
}

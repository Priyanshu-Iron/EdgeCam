package com.edgecam.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    // Created here so each registers with CameraGate before any tab shows.
    private val probe: ProbeViewModel by viewModels()
    private val calibration: CalibrationViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Creates the app-specific external files directory so adb can reach it.
        getExternalFilesDir(null)
        // Touch both view models now so each has registered its cancel hook with CameraGate.
        listOf<Any>(probe, calibration)
        // Observed here, not in a screen, so it holds whichever tab is showing. A backgrounded app loses the camera,
        // which would be recorded as a hardware verdict; a rotation keeps the run.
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
            MaterialTheme {
                PermissionGate {
                    var tab by rememberSaveable { mutableIntStateOf(0) }
                    Column(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
                        PrimaryTabRow(selectedTabIndex = tab) {
                            TABS.forEachIndexed { index, title ->
                                Tab(selected = tab == index, onClick = { tab = index }, text = { Text(title) })
                            }
                        }
                        when (tab) {
                            0 -> ProbeScreen()
                            1 -> CaptureScreen()
                            else -> CalibrationScreen()
                        }
                    }
                }
            }
        }
    }

    private companion object {
        val TABS = listOf("Probe", "Capture", "Calibrate")
    }
}

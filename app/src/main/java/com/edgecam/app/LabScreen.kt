package com.edgecam.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

private val TABS = listOf("Tests", "Capture", "Calibrate", "Thermal")

/** Tools for measuring this phone's cameras: capability tests, test bursts, calibration sessions and the thermal log. */
@Composable
fun LabScreen() {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = tab) {
            TABS.forEachIndexed { index, title ->
                Tab(selected = tab == index, onClick = { tab = index }, text = { Text(title, maxLines = 1) })
            }
        }
        when (tab) {
            0 -> ProbeScreen()
            1 -> CaptureScreen()
            2 -> CalibrationScreen()
            else -> ThermalLogScreen()
        }
    }
}

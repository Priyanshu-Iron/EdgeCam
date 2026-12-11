package com.edgecam.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private val TABS = listOf("Probe", "Capture", "Calibrate", "Processing")

/** Behind the camera's gear: a back arrow and the M0/M1 tabs (unchanged) plus Processing. */
@Composable
fun DeveloperScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            var tab by rememberSaveable { mutableIntStateOf(0) }
            Column(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .semantics { contentDescription = "Back to camera" }
                            .clickable(role = Role.Button, onClick = onBack),
                        contentAlignment = Alignment.Center,
                    ) {
                        BackArrow()
                    }
                    PrimaryTabRow(selectedTabIndex = tab, modifier = Modifier.weight(1f)) {
                        TABS.forEachIndexed { index, title ->
                            Tab(selected = tab == index, onClick = { tab = index }, text = { Text(title, maxLines = 1) })
                        }
                    }
                }
                when (tab) {
                    0 -> ProbeScreen()
                    1 -> CaptureScreen()
                    2 -> CalibrationScreen()
                    else -> ProcessingScreen()
                }
            }
        }
    }
}

@Composable
private fun BackArrow() {
    val color = MaterialTheme.colorScheme.onSurface
    Canvas(modifier = Modifier.size(24.dp)) {
        val w = 2.dp.toPx()
        val y = size.height / 2
        drawLine(color, Offset(size.width * 0.2f, y), Offset(size.width * 0.85f, y), w, StrokeCap.Round)
        drawLine(color, Offset(size.width * 0.2f, y), Offset(size.width * 0.5f, y - size.height * 0.3f), w, StrokeCap.Round)
        drawLine(color, Offset(size.width * 0.2f, y), Offset(size.width * 0.5f, y + size.height * 0.3f), w, StrokeCap.Round)
    }
}

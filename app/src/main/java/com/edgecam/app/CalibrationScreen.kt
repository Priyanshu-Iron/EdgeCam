package com.edgecam.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.edgecam.core.probe.ProbeState

@Composable
fun CalibrationScreen() {
    val vm: CalibrationViewModel = viewModel()
    val roles by vm.roles.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val view by vm.view.collectAsStateWithLifecycle()
    val outcome by vm.outcome.collectAsStateWithLifecycle()
    val canContinue by vm.canContinue.collectAsStateWithLifecycle()
    val running by vm.running.collectAsStateWithLifecycle()
    val gateBusy by CameraGate.busy.collectAsStateWithLifecycle()
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val cameraId = chosen ?: roles?.main
    val busy = running || gateBusy || state is ProbeState.Running || state is ProbeState.AwaitingSetup || state == ProbeState.PausedThermal

    // The import runs every time the tab opens (and when the camera changes).
    LaunchedEffect(cameraId) { cameraId?.let { vm.refresh(it) } }

    LazyColumn(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text("Calibration", style = MaterialTheme.typography.titleLarge) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                roles?.let { r ->
                    listOfNotNull("Main" to r.main, r.ultrawide?.let { "Ultrawide" to it }).forEach { (label, id) ->
                        FilterChip(selected = id == cameraId, enabled = !busy, onClick = { chosen = id }, label = { Text("$label ($id)") })
                    }
                }
            }
        }
        view?.let { v ->
            items(v.importNotes) { (label, text) -> LabeledValue(label, text) }
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    androidx.compose.foundation.layout.Column(
                        modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("Stored calibration", style = MaterialTheme.typography.titleMedium)
                        v.stored.forEach { (label, text) -> LabeledValue(label, text) }
                    }
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !busy && cameraId != null, onClick = { cameraId?.let { vm.startNew(it, CalibrationSession.DARK) } }) {
                    Text("Dark session")
                }
                Button(enabled = !busy && cameraId != null, onClick = { cameraId?.let { vm.startNew(it, CalibrationSession.FLAT) } }) {
                    Text("Flat session")
                }
                if (canContinue) {
                    Button(enabled = !busy && cameraId != null, onClick = { cameraId?.let { vm.continueRun(it) } }) { Text("Continue") }
                }
            }
        }
        item {
            androidx.compose.foundation.layout.Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RunProgress(state, onReady = { vm.confirmSetup() }, done = { if (outcome?.allWorked == false) "Finished with problems" else "Done" })
            }
        }
        outcome?.let { o ->
            item { Text(o.headline, color = if (o.allWorked) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error) }
            items(o.steps) { (flow, text) -> LabeledValue(flow, text) }
        }
        error?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
    }
}

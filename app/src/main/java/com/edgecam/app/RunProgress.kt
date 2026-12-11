package com.edgecam.app

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.edgecam.core.probe.ProbeState

/** A label with its value underneath; shared by the Probe and Calibrate tabs. */
@Composable
fun LabeledValue(label: String, text: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * The run's progress line and, while a test waits for the user, its setup instruction with a "Ready" button.
 * [done] is what to show for [ProbeState.Done].
 */
@Composable
fun RunProgress(state: ProbeState, onReady: () -> Unit, done: (ProbeState.Done) -> String = { "Done" }) {
    when (state) {
        is ProbeState.Running -> Text("Running ${state.test} (${state.index} of ${state.total})")
        ProbeState.PausedThermal -> Text("Paused: phone is hot")
        is ProbeState.AwaitingSetup -> {
            Text(state.instruction)
            Button(onClick = onReady) { Text("Ready") }
        }
        is ProbeState.Done -> Text(done(state))
        ProbeState.Idle -> Unit
    }
}

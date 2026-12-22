package com.edgecam.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.edgecam.app.camera.JobSummary
import com.edgecam.core.hdr.HdrSettings
import com.edgecam.core.night.NightSettings
import com.edgecam.core.night.NightSettingsStore
import com.edgecam.core.night.PoolSizing
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.edgecam.core.hdr.HdrSettingsStore
import com.edgecam.core.hdr.HotPath
import com.edgecam.core.jobs.JobRecord
import com.edgecam.processing.ProcessingHub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MIN_BASE_FRAMES = 3 // ruling P19: HdrSettingsStore clamps to 3..15
private const val MAX_BASE_FRAMES = 15
private const val SHOWN_JOBS = 20

/**
 * Developer tab "Processing": the HDR settings (saved with [HdrSettingsStore]; the camera reads them when it reopens)
 * and the newest 20 job records with every honesty field (spec 10).
 */
@Composable
fun ProcessingScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { HdrSettingsStore(context.getExternalFilesDir(null) ?: context.filesDir) }
    val nightStore = remember { NightSettingsStore(context.getExternalFilesDir(null) ?: context.filesDir) }
    val nightLock = remember { Mutex() }
    var night by remember { mutableStateOf<NightSettings?>(null) }
    fun updateNight(change: (NightSettings) -> NightSettings) {
        scope.launch {
            nightLock.withLock {
                night = withContext(Dispatchers.IO) { change(nightStore.load()).sanitized().also(nightStore::save) }
            }
        }
    }
    var settings by remember { mutableStateOf<HdrSettings?>(null) }
    var jobsFlow by remember { mutableStateOf<StateFlow<List<JobRecord>>>(MutableStateFlow(emptyList())) }
    LaunchedEffect(Unit) {
        night = withContext(Dispatchers.IO) { nightStore.load() }
        settings = withContext(Dispatchers.IO) { store.load() }
        jobsFlow = withContext(Dispatchers.IO) { ProcessingHub.get(context).jobs }
    }
    val jobs by jobsFlow.collectAsStateWithLifecycle()

    fun update(change: (HdrSettings) -> HdrSettings) {
        scope.launch {
            // Re-read so the camera's RAW pill (saved by the camera screen) is not overwritten.
            val next = withContext(Dispatchers.IO) { change(store.load()).also(store::save) }
            settings = next
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { Text("HDR settings", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp)) }
        settings?.let { s ->
            item {
                SettingSwitch("Burst folder on the hot path (off: in memory)", s.hotPath == HotPath.FOLDER) { on ->
                    update { it.copy(hotPath = if (on) HotPath.FOLDER else HotPath.MEMORY) }
                }
            }
            item { SettingSwitch("Keep input burst", s.keepInputBurst) { on -> update { it.copy(keepInputBurst = on) } } }
            item { SettingSwitch("Bracketing (long frame)", s.bracket) { on -> update { it.copy(bracket = on) } } }
            item {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Base frames", modifier = Modifier.weight(1f))
                    OutlinedButton(
                        enabled = s.baseFrames > MIN_BASE_FRAMES,
                        onClick = { update { it.copy(baseFrames = (it.baseFrames - 1).coerceIn(MIN_BASE_FRAMES, MAX_BASE_FRAMES)) } },
                    ) { Text("-") }
                    Text("${s.baseFrames}")
                    OutlinedButton(
                        enabled = s.baseFrames < MAX_BASE_FRAMES,
                        onClick = { update { it.copy(baseFrames = (it.baseFrames + 1).coerceIn(MIN_BASE_FRAMES, MAX_BASE_FRAMES)) } },
                    ) { Text("+") }
                }
            }
            item {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Light flicker reduction", modifier = Modifier.weight(1f))
                    for (hz in listOf(50, 60, 0)) {
                        OutlinedButton(enabled = s.lightingHz != hz, onClick = { update { it.copy(lightingHz = hz) } }) {
                            Text(if (hz == 0) "Off" else "$hz Hz")
                        }
                    }
                }
            }
            item {
                Text(
                    "Frame pool: ${PoolSizing.capacity(s.baseFrames, night?.maxFrames ?: 15)} RAW buffers. The camera uses these settings when it reopens.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        night?.let { n ->
            item { Text("Night, Super Res and Astro", style = MaterialTheme.typography.titleMedium) }
            item { Stepper("Maximum frames", n.maxFrames.toString(), n.maxFrames, 3, 15) { delta ->
                updateNight { it.copy(maxFrames = it.maxFrames + delta) }
            } }
            item { Stepper("Handheld budget", "${n.handheldBudgetMs / 1000.0} s", n.handheldBudgetMs, 1000, 6000) { delta ->
                updateNight { it.copy(handheldBudgetMs = it.handheldBudgetMs + delta * 500) }
            } }
            item { Stepper("Tripod budget", "${n.tripodBudgetMs / 1000.0} s", n.tripodBudgetMs, 1000, 6000) { delta ->
                updateNight { it.copy(tripodBudgetMs = it.tripodBudgetMs + delta * 500) }
            } }
            item { Stepper("Night color smoothing", n.shadowColorSmoothing.toString(), n.shadowColorSmoothing, 0, 4) { delta ->
                updateNight { it.copy(shadowColorSmoothing = it.shadowColorSmoothing + delta) }
            } }
            item { Stepper("Night sharpening", "${n.sharpeningPercent}%", n.sharpeningPercent, 0, 60) { delta ->
                updateNight { it.copy(sharpeningPercent = it.sharpeningPercent + delta * 5) }
            } }
            item { SettingSwitch("Blur rescue", n.blurRescue) { on -> updateNight { it.copy(blurRescue = on) } } }
            item { SettingSwitch("Keep input bursts for these modes", n.keepInputBurst) { on -> updateNight { it.copy(keepInputBurst = on) } } }
        }
        item { Text("Jobs (newest $SHOWN_JOBS)", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp)) }
        if (jobs.isEmpty()) item { Text("No jobs yet.") }
        items(jobs.take(SHOWN_JOBS), key = { it.jobId }) { job ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(job.mode.uppercase(), style = MaterialTheme.typography.labelMedium)
                    JobSummary.lines(job).forEachIndexed { i, line ->
                        Text(
                            line,
                            style = if (i == 0) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodySmall,
                            color = if (line.startsWith("error:")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun Stepper(label: String, text: String, value: Int, min: Int, max: Int, change: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f))
        OutlinedButton(enabled = value > min, onClick = { change(-1) }) { Text("−") }
        Text(text)
        OutlinedButton(enabled = value < max, onClick = { change(1) }) { Text("+") }
    }
}

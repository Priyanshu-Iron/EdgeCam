package com.edgecam.app

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.edgecam.camera.AdvertisedProfile
import com.edgecam.core.TestResult
import com.edgecam.core.probe.ProbeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class CameraView(val summary: List<Pair<String, String>>, val dump: List<Pair<String, String>>)

@Composable
fun ProbeScreen() {
    val context = LocalContext.current
    val probe: ProbeViewModel = viewModel()
    val dumper = probe.dumper
    val scope = rememberCoroutineScope()

    var ids by remember { mutableStateOf<List<String>?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var view by remember { mutableStateOf<CameraView?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saveStatus by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        try {
            val found = withContext(Dispatchers.Default) { dumper.cameraIds() }
            ids = found
            selected = found.firstOrNull()
        } catch (e: Exception) {
            loadError = "Could not list cameras: ${e.message}"
        }
    }
    LaunchedEffect(selected) {
        val id = selected ?: return@LaunchedEffect
        view = null
        try {
            view = withContext(Dispatchers.Default) {
                CameraView(
                    summary = dumper.summary(id),
                    dump = dumper.dump(id).map { (name, value) -> name to value.toString() },
                )
            }
        } catch (e: Exception) {
            loadError = "Could not read camera $id: ${e.message}"
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Camera capabilities", style = MaterialTheme.typography.titleLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ids.orEmpty().forEach { id ->
                FilterChip(selected = id == selected, onClick = { selected = id }, label = { Text("Camera $id") })
            }
        }
        Button(
            enabled = !saving && ids != null,
            onClick = {
                saving = true
                saveStatus = null
                scope.launch {
                    saveStatus = try {
                        withContext(Dispatchers.IO) {
                            val store = probe.store
                            val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
                            store.save(AdvertisedProfile.build(dumper, version, store.load(), probe.thermal.probeSources()))
                        }
                        "Saved advertised values"
                    } catch (e: Exception) {
                        "Save failed: ${e.message ?: e.javaClass.simpleName}"
                    }
                    saving = false
                }
            },
        ) { Text("Save advertised values") }
        saveStatus?.let { Text(it) }
        ActiveTests(probe)
        loadError?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        val current = view
        if (current == null && loadError == null) {
            CircularProgressIndicator()
        } else if (current != null) {
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                item { Text("Summary", style = MaterialTheme.typography.titleMedium) }
                items(current.summary) { (label, text) -> LabeledValue(label, text) }
                item { Text("Full dump", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp)) }
                items(current.dump) { (name, text) -> LabeledValue(name, text) }
            }
        }
    }
}

@Composable
private fun LabeledValue(label: String, text: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ActiveTests(probe: ProbeViewModel) {
    val activity = LocalActivity.current
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(activity) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    // A backgrounded app loses the camera, which would be recorded as a hardware verdict; a rotation keeps the run.
    DisposableEffect(lifecycleOwner, activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && activity?.isChangingConfigurations != true) probe.cancelRun()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val roles by probe.roles.collectAsStateWithLifecycle()
    val state by probe.state.collectAsStateWithLifecycle()
    val error by probe.error.collectAsStateWithLifecycle()
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val cameraId = chosen ?: roles?.main
    var saved by remember { mutableStateOf<Map<String, TestResult>>(emptyMap()) }
    var needsReprobe by remember { mutableStateOf(false) }
    LaunchedEffect(cameraId, state) {
        val id = cameraId ?: return@LaunchedEffect
        val (tests, stale) = withContext(Dispatchers.IO) { probe.saved(id) }
        saved = tests
        needsReprobe = stale
    }
    val busy = state is ProbeState.Running || state is ProbeState.AwaitingSetup || state == ProbeState.PausedThermal

    Text("Active tests", style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        roles?.let { r ->
            listOfNotNull("Main" to r.main, r.ultrawide?.let { "Ultrawide" to it }).forEach { (label, id) ->
                FilterChip(selected = id == cameraId, enabled = !busy, onClick = { chosen = id }, label = { Text("$label ($id)") })
            }
        }
    }
    if (needsReprobe) Text("The system was updated since the last probe. Run the tests again.", color = MaterialTheme.colorScheme.error)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(enabled = !busy && cameraId != null, onClick = { cameraId?.let { probe.start(it, resume = false) } }) {
            Text("Run all tests")
        }
        if (saved.isNotEmpty() && !needsReprobe) {
            Button(enabled = !busy, onClick = { cameraId?.let { probe.start(it, resume = true) } }) { Text("Continue") }
        }
    }
    when (val s = state) {
        is ProbeState.Running -> Text("Running ${s.test} (${s.index} of ${s.total})")
        ProbeState.PausedThermal -> Text("Paused: phone is hot")
        is ProbeState.AwaitingSetup -> {
            Text(s.instruction)
            Button(onClick = { probe.confirmSetup() }) { Text("Ready") }
        }
        is ProbeState.Done -> Text("Done")
        ProbeState.Idle -> Unit
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    saved.forEach { (name, result) ->
        LabeledValue(name, "${result.verdict.name.lowercase()}${result.reason?.let { ": $it" }.orEmpty()}")
    }
}

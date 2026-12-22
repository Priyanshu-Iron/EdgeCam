package com.edgecam.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.edgecam.app.camera.CaptureMode
import com.edgecam.app.camera.JobSummary
import com.edgecam.app.ui.EdgeCamType
import com.edgecam.app.ui.LocalPalette
import com.edgecam.core.hdr.HdrSettings
import com.edgecam.core.hdr.HdrSettingsStore
import com.edgecam.core.hdr.HotPath
import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.night.NightSettings
import com.edgecam.core.night.NightSettingsStore
import com.edgecam.processing.ProcessingHub
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val MIN_BASE_FRAMES = 3 // HdrSettingsStore clamps to 3..15
private const val MAX_BASE_FRAMES = 15
private const val SHOWN_JOBS = 20

private enum class Page(val title: String) { MAIN("Settings"), PHOTOS("Recent photos"), LAB("Camera lab"), ABOUT("About") }

/** Everything that is not needed while framing a photo. Back goes to the settings list first, then to the camera. */
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(Page.MAIN) }
    val back = { if (page == Page.MAIN) onBack() else page = Page.MAIN }
    BackHandler(onBack = back)
    val palette = LocalPalette.current
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().background(palette.deck).statusBarsPadding().height(64.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(palette.ink, if (page == Page.MAIN) "Back to camera" else "Back to settings", back)
                Text(page.title, style = MaterialTheme.typography.titleLarge, color = palette.ink)
            }
            Box(Modifier.weight(1f).navigationBarsPadding()) {
                when (page) {
                    Page.MAIN -> Options(onOpen = { page = it })
                    Page.PHOTOS -> RecentPhotos()
                    Page.LAB -> LabScreen()
                    Page.ABOUT -> About()
                }
            }
        }
    }
}

/** Saved with the settings stores; the camera reads them when it reopens. */
@Composable
private fun Options(onOpen: (Page) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dir = remember { context.getExternalFilesDir(null) ?: context.filesDir }
    val store = remember { HdrSettingsStore(dir) }
    val nightStore = remember { NightSettingsStore(dir) }
    val lock = remember { Mutex() }
    var settings by remember { mutableStateOf<HdrSettings?>(null) }
    var night by remember { mutableStateOf<NightSettings?>(null) }
    LaunchedEffect(Unit) {
        settings = withContext(Dispatchers.IO) { store.load() }
        night = withContext(Dispatchers.IO) { nightStore.load() }
    }
    // Re-read before each change so the camera's RAW switch is not overwritten.
    fun update(change: (HdrSettings) -> HdrSettings) {
        scope.launch { lock.withLock { settings = withContext(Dispatchers.IO) { change(store.load()).also(store::save) } } }
    }
    fun updateNight(change: (NightSettings) -> NightSettings) {
        scope.launch { lock.withLock { night = withContext(Dispatchers.IO) { change(nightStore.load()).sanitized().also(nightStore::save) } } }
    }

    val s = settings ?: return
    val n = night ?: return
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
        item { Section("Lighting") }
        item {
            Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Light flicker reduction")
                Text("Stops moving bands under lamps. Match your mains power: 50 Hz in most of the world, 60 Hz in the Americas and parts of Asia.",
                    style = MaterialTheme.typography.bodySmall)
                Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (hz in listOf(50, 60, 0)) {
                        FilterChip(s.lightingHz == hz, { update { it.copy(lightingHz = hz) } }, { Text(if (hz == 0) "Off" else "$hz Hz") })
                    }
                }
            }
        }

        item { Section("HDR") }
        item { Stepper("Frames per photo", "${s.baseFrames}", s.baseFrames, MIN_BASE_FRAMES, MAX_BASE_FRAMES) { d ->
            update { it.copy(baseFrames = (it.baseFrames + d).coerceIn(MIN_BASE_FRAMES, MAX_BASE_FRAMES)) }
        } }
        item { SettingSwitch("Add a long exposure in high contrast", "Cleaner shadows when part of the scene is very bright.", s.bracket) { on ->
            update { it.copy(bracket = on) }
        } }

        item { Section("Night, Super Res and Astro") }
        item { Stepper("Most frames per photo", "${n.maxFrames}", n.maxFrames, 3, 15) { d -> updateNight { it.copy(maxFrames = it.maxFrames + d) } } }
        item { Stepper("Longest handheld capture", "${n.handheldBudgetMs / 1000.0} s", n.handheldBudgetMs, 1000, 6000) { d ->
            updateNight { it.copy(handheldBudgetMs = it.handheldBudgetMs + d * 500) }
        } }
        item { Stepper("Longest tripod capture", "${n.tripodBudgetMs / 1000.0} s", n.tripodBudgetMs, 1000, 6000) { d ->
            updateNight { it.copy(tripodBudgetMs = it.tripodBudgetMs + d * 500) }
        } }
        item { SettingSwitch("Blur rescue", "Gives blurred frames less weight. Night and Super Res only.", n.blurRescue) { on -> updateNight { it.copy(blurRescue = on) } } }
        item { Stepper("Night color smoothing", "${n.shadowColorSmoothing}", n.shadowColorSmoothing, 0, 4) { d ->
            updateNight { it.copy(shadowColorSmoothing = it.shadowColorSmoothing + d) }
        } }
        item { Stepper("Night sharpening", "${n.sharpeningPercent}%", n.sharpeningPercent, 0, 60) { d ->
            updateNight { it.copy(sharpeningPercent = it.sharpeningPercent + d * 5) }
        } }

        item { Section("Original frames") }
        item { SettingSwitch("Keep HDR frames", "Saves every RAW frame of the burst. Uses a lot of storage.", s.keepInputBurst) { on ->
            update { it.copy(keepInputBurst = on) }
        } }
        item { SettingSwitch("Keep Night, Super Res and Astro frames", null, n.keepInputBurst) { on -> updateNight { it.copy(keepInputBurst = on) } } }
        item { SettingSwitch("Process from storage", "Slower. Use it only to troubleshoot processing in memory.", s.hotPath == HotPath.FOLDER) { on ->
            update { it.copy(hotPath = if (on) HotPath.FOLDER else HotPath.MEMORY) }
        } }

        item { Section("More") }
        item { PageLink("Recent photos", "How each photo was captured and processed") { onOpen(Page.PHOTOS) } }
        item { PageLink("Camera lab", "Sensor tests, test captures and calibration") { onOpen(Page.LAB) } }
        item { PageLink("About", "Version and licences") { onOpen(Page.ABOUT) } }
    }
}

@Composable
private fun RecentPhotos() {
    val context = LocalContext.current
    var flow by remember { mutableStateOf<StateFlow<List<JobRecord>>?>(null) }
    LaunchedEffect(Unit) { flow = withContext(Dispatchers.IO) { ProcessingHub.get(context).jobs } }
    val tuned by produceState("") { value = withContext(Dispatchers.IO) { TunedOverlay.get(context).label } }
    val jobs by (flow ?: return).collectAsStateWithLifecycle()
    val time = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
        item { Text(tuned, Modifier.padding(top = 14.dp), style = MaterialTheme.typography.bodySmall) }
        if (jobs.isEmpty()) item { Text("No photos yet. Take one, then come back to see how it was made.", Modifier.padding(top = 14.dp)) }
        items(jobs.take(SHOWN_JOBS), key = { it.jobId }) { job ->
            Column(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val mode = CaptureMode.entries.firstOrNull { it.style?.jobMode == job.mode } ?: CaptureMode.HDR
                Text("${mode.label}, ${time.format(Date(job.createdAtMs))}", style = MaterialTheme.typography.titleSmall)
                JobSummary.lines(job).forEach { line ->
                    Text(line, style = MaterialTheme.typography.bodySmall,
                        color = if (line.startsWith("error:")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                }
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun About() {
    val context = LocalContext.current
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
    val licences = remember { context.assets.list("licenses").orEmpty().sorted() }
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("EdgeCam $version", style = MaterialTheme.typography.titleMedium) }
        item { Text("A research camera that merges bursts of RAW frames on the phone. Copyright 2026 Priyanshu. Licensed under the Apache License, Version 2.0.") }
        item { Text("Licences", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp)) }
        for (file in licences) {
            val shown = file == open
            item(key = file) {
                PageLink(file.removeSuffix(".txt"), if (shown) "Hide the text" else "Show the text") { open = if (shown) null else file }
            }
            if (shown) item(key = "$file text") {
                val text = remember(file) { context.assets.open("licenses/$file").bufferedReader().use { it.readText() } }
                Text(text, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun BackButton(color: Color, description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(24.dp)) {
            val w = 2.5.dp.toPx()
            val tip = Offset(size.width * 0.15f, size.height / 2)
            drawLine(color, tip, Offset(size.width * 0.88f, tip.y), w, StrokeCap.Round)
            for (dy in listOf(-0.28f, 0.28f)) drawLine(color, tip, Offset(size.width * 0.43f, size.height * (0.5f + dy)), w, StrokeCap.Round)
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 28.dp, bottom = 4.dp).semantics { heading() })
}

@Composable
private fun Labels(label: String, hint: String?, modifier: Modifier) {
    Column(modifier) {
        Text(label)
        if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun PageLink(label: String, hint: String, onClick: () -> Unit) {
    Labels(label, hint, Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(vertical = 12.dp))
}

@Composable
internal fun SettingSwitch(label: String, hint: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    val p = LocalPalette.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Labels(label, hint, Modifier.weight(1f))
        Switch(checked, onCheckedChange = null, colors = SwitchDefaults.colors(
            uncheckedTrackColor = p.page, uncheckedThumbColor = p.ink, uncheckedBorderColor = p.ink))
    }
}

@Composable
private fun Stepper(label: String, text: String, value: Int, min: Int, max: Int, change: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        StepButton("−", "Less: $label", value > min) { change(-1) }
        Text(text, textAlign = TextAlign.Center, style = EdgeCamType.Control, modifier = Modifier.widthIn(min = 52.dp))
        StepButton("+", "More: $label", value < max) { change(1) }
    }
}

@Composable
private fun StepButton(sign: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick, Modifier.size(48.dp).semantics { contentDescription = description }, enabled, contentPadding = PaddingValues(0.dp)) {
        Text(sign, style = MaterialTheme.typography.titleMedium)
    }
}

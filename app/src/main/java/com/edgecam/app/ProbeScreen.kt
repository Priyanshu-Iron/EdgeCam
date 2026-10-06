package com.edgecam.app

import android.hardware.camera2.CameraManager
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.edgecam.camera.AdvertisedProfile
import com.edgecam.camera.CharacteristicsDumper
import com.edgecam.camera.VendorTags
import com.edgecam.core.ProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class CameraView(val summary: List<Pair<String, String>>, val dump: List<Pair<String, String>>)

@Composable
fun ProbeScreen() {
    val context = LocalContext.current
    val dumper = remember { CharacteristicsDumper(context.getSystemService(CameraManager::class.java), VendorTags.catalog(context)) }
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
                            val store = ProfileStore(checkNotNull(context.getExternalFilesDir(null)) { "No external files directory" })
                            val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
                            store.save(AdvertisedProfile.build(dumper, version, store.load(), emptyMap()))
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

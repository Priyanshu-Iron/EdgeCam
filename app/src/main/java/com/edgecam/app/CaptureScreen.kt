package com.edgecam.app

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.edgecam.camera.BurstCapturer
import com.edgecam.camera.CameraFailure
import com.edgecam.camera.CameraRoles
import com.edgecam.camera.CameraSessionController
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.CharacteristicsDumper
import com.edgecam.camera.GyroRecorder
import com.edgecam.camera.Roles
import com.edgecam.camera.ThermalMonitor
import com.edgecam.core.BurstStore
import com.edgecam.core.InsufficientSpaceException
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val PREVIEW_WIDTH = 1920
private const val PREVIEW_HEIGHT = 1080
private const val MAX_FRAMES = 30

/** The advertised manual ranges of one camera. */
private class ManualRanges(val iso: IntRange, val exposureNs: LongRange)

@Composable
fun CaptureScreen() {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val probe: ProbeViewModel = viewModel()
    val probeRunning by CameraGate.busy.collectAsStateWithLifecycle()
    DisposableEffect(activity) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // A probe or calibration run keeps the screen on by itself; MainActivity clears the flag when it ends.
        onDispose { if (!CameraGate.busy.value) activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    val manager = remember { context.getSystemService(CameraManager::class.java) }
    val gyro = remember { GyroRecorder(context.applicationContext) }
    val thermal = remember { ThermalMonitor(context.applicationContext) }
    DisposableEffect(Unit) {
        onDispose {
            gyro.stop()
            thermal.stop()
        }
    }
    val capturer = remember {
        val filesDir = checkNotNull(context.getExternalFilesDir(null)) { "No external files directory" }
        BurstCapturer(context, gyro, thermal, BurstStore(File(filesDir, "bursts")))
    }
    // The preview session and a burst never hold the camera at the same time.
    val cameraMutex = probe.cameraMutex
    val scope = rememberCoroutineScope()

    val roles by produceState<Roles?>(null) {
        value = withContext(Dispatchers.Default) { CameraRoles.resolve(CharacteristicsDumper(manager)) }
    }
    var cameraId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(roles) { if (cameraId == null) cameraId = roles?.main }
    val ranges = remember(cameraId) { cameraId?.let { manualRanges(manager, it) } }

    var manual by remember { mutableStateOf(false) }
    var isoText by remember { mutableStateOf("") }
    var exposureMsText by remember { mutableStateOf("") }
    var frameCountText by remember { mutableStateOf("10") }
    var surface by remember { mutableStateOf<Surface?>(null) }
    var capturing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }

    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    val visible = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val previewCamera = cameraId
    val previewSurface = surface
    LaunchedEffect(previewCamera, previewSurface, capturing, visible, probeRunning) {
        if (previewCamera == null || previewSurface == null || capturing || !visible || probeRunning) return@LaunchedEffect
        previewError = null
        cameraMutex.withLock {
            withContext(Dispatchers.Default) {
                CameraSessionController(context, previewCamera).use { controller ->
                    try {
                        controller.open()
                        controller.configure(null, previewSurface)
                        controller.awaitConvergedOrLatest(Long.MAX_VALUE)
                        awaitCancellation()
                    } catch (e: CameraFailure) {
                        previewError = "Preview: ${cameraErrorText(e)}"
                    }
                }
            }
        }
    }

    val frameCount = frameCountText.toIntOrNull()?.takeIf { it in 1..MAX_FRAMES }
    val iso = isoText.toIntOrNull()?.takeIf { ranges != null && it in ranges.iso }
    val exposureNs = exposureMsText.toDoubleOrNull()?.let { (it * 1_000_000).toLong() }
        ?.takeIf { ranges != null && it in ranges.exposureNs }
    val settingsValid = frameCount != null && (!manual || (iso != null && exposureNs != null))

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (probeRunning) {
            Text("A probe or calibration run is in progress.", modifier = Modifier.align(Alignment.CenterHorizontally))
        } else AndroidView(
            modifier = Modifier.fillMaxWidth(0.6f).aspectRatio(PREVIEW_HEIGHT.toFloat() / PREVIEW_WIDTH).align(Alignment.CenterHorizontally),
            factory = { viewContext ->
                SurfaceView(viewContext).apply {
                    holder.setFixedSize(PREVIEW_WIDTH, PREVIEW_HEIGHT)
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            surface = holder.surface
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            surface = null
                        }
                    })
                }
            },
        )
        previewError?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            roles?.let { r ->
                listOfNotNull("Main" to r.main, r.ultrawide?.let { "Ultrawide" to it }).forEach { (label, id) ->
                    FilterChip(
                        selected = id == cameraId,
                        enabled = !capturing,
                        onClick = { cameraId = id },
                        label = { Text("$label ($id)") },
                    )
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (manual) "Manual" else "Auto")
            Switch(checked = manual, enabled = !capturing, onCheckedChange = { manual = it })
        }
        if (manual && ranges != null) {
            OutlinedTextField(
                value = isoText,
                onValueChange = { isoText = it },
                label = { Text("ISO (${ranges.iso.first} to ${ranges.iso.last})") },
                isError = iso == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
            )
            OutlinedTextField(
                value = exposureMsText,
                onValueChange = { exposureMsText = it },
                label = { Text("Exposure ms (${msText(ranges.exposureNs.first)} to ${msText(ranges.exposureNs.last)})") },
                isError = exposureNs == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
            )
        }
        OutlinedTextField(
            value = frameCountText,
            onValueChange = { frameCountText = it },
            label = { Text("Frames (1 to $MAX_FRAMES)") },
            isError = frameCount == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
        )
        Button(
            enabled = !capturing && !probeRunning && settingsValid && cameraId != null,
            onClick = {
                val settings = CaptureSettings(
                    cameraId = cameraId!!,
                    frameCount = frameCount!!,
                    format = ImageFormat.RAW_SENSOR,
                    manual = manual,
                    exposureTimeNs = exposureNs.takeIf { manual },
                    iso = iso.takeIf { manual },
                )
                capturing = true
                message = "Capturing..."
                scope.launch {
                    message = try {
                        cameraMutex.withLock {
                            val burst = capturer.capture(settings, surface)
                            "Saved ${burst.manifest.frames.count { it.file != null }} frames to ${burst.folder?.name}"
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: InsufficientSpaceException) {
                        "Not enough space: needs ${megabytes(e.neededBytes)} MB, ${megabytes(e.availableBytes)} MB free"
                    } catch (e: CameraFailure) {
                        cameraErrorText(e)
                    } catch (e: Exception) {
                        "Capture failed: ${e.message ?: e.javaClass.simpleName}"
                    } finally {
                        capturing = false
                    }
                }
            },
        ) { Text("Capture burst") }
        message?.let { Text(it) }
    }
}

private fun manualRanges(manager: CameraManager, cameraId: String): ManualRanges? {
    val c = manager.getCameraCharacteristics(cameraId)
    val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return null
    val exposure = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return null
    return ManualRanges(iso.lower..iso.upper, exposure.lower..exposure.upper)
}

private fun cameraErrorText(e: CameraFailure): String = "Camera error ${e.code ?: "-"}: ${e.message}"

private fun megabytes(bytes: Long): Long = bytes / (1024 * 1024)

private fun msText(ns: Long): String = "%.3f".format(ns / 1e6)

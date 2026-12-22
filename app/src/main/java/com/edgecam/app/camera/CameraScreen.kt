package com.edgecam.app.camera

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.SurfaceTexture
import android.net.Uri
import android.view.HapticFeedbackConstants
import android.view.TextureView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.edgecam.app.ui.EdgeCamType
import com.edgecam.app.ui.LocalPalette
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Spec section 8: the full-screen HDR camera (portrait, edge-to-edge). [onOpenSettings] runs after the camera closes. */
@Composable
fun CameraScreen(vm: CameraViewModel, onOpenSettings: () -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val lens by vm.lensIndex.collectAsStateWithLifecycle()
    val moments by vm.shutterMoments.collectAsStateWithLifecycle()
    val lastPhoto by vm.lastPhotoUri.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val view = LocalView.current

    LifecycleEventEffect(Lifecycle.Event.ON_START) { vm.setActive(true) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.setActive(false) }
    DisposableEffect(Unit) { onDispose { vm.setActive(false) } }

    val rotation = rememberIconRotation(ui.iconRotation)

    val palette = LocalPalette.current
    val capturing = ui.shutter == ShutterState.Capturing
    Column(Modifier.fillMaxSize().background(palette.deck).systemBarsPadding()) {
        Readout(plan = ui.planLabel, notice = ui.notice)
        Viewfinder(vm = vm, ui = ui)
        // Everything touched sits below the picture, within reach of the thumb.
        Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp), verticalArrangement = Arrangement.SpaceEvenly) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (ui.mode.supportsRaw) RawSwitch(ui.keepRaw, enabled = !capturing, onToggle = vm::toggleRaw) else Spacer(Modifier)
                SettingsButton(enabled = !capturing) {
                    vm.setActive(false)
                    onOpenSettings()
                }
            }
            ModeDial(ui.mode, !capturing, onSelect = { mode ->
                if (mode != ui.mode) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                vm.switchMode(mode)
            })
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    ThumbnailButton(ui.thumbnail, lastPhoto, rotation, onOpen = { uri -> openPhoto(context, uri) })
                }
                ShutterButton(
                    state = ui.shutter,
                    pressCount = moments,
                    frames = ui.frames ?: 0,
                    longFrame = ui.longFrame,
                    rotation = rotation,
                    fraction = ui.captureFraction,
                    duration = ui.duration,
                    modeLabel = ui.mode.label,
                    countdown = ui.countdown,
                    onPress = {
                        val started = vm.onShutter()
                        view.performHapticFeedback(
                            if (started) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.REJECT,
                        )
                    },
                )
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    LensToggle(labels = ui.lensLabels, selected = lens, rotation = rotation, onToggle = vm::switchLens)
                }
            }
        }
    }
}

/** Icons and labels turn with the device (250 ms, fast-out-slow-in) by the shortest way round; the layout does not. */
@Composable
private fun rememberIconRotation(target: Int): Float {
    var accumulated by remember { mutableFloatStateOf(target.toFloat()) }
    LaunchedEffect(target) {
        val delta = Math.floorMod(target - accumulated.roundToInt() + 180, 360) - 180
        accumulated += delta
    }
    val animated by animateFloatAsState(accumulated, tween(250, easing = FastOutSlowInEasing), label = "iconRotation")
    return animated
}

/** The state is in the words as well as the fill, so it reads at a glance and without colour. */
@Composable
private fun RawSwitch(on: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    val p = LocalPalette.current
    val shape = RoundedCornerShape(18.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.height(48.dp).toggleable(on, enabled, Role.Switch) { onToggle() }
            .semantics { contentDescription = "Save a RAW file with each photo" },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.height(36.dp).background(if (on) p.plate else Color.Transparent, shape).border(2.dp, p.ink, shape)
                .padding(horizontal = 14.dp),
        ) { Text(if (on) "RAW on" else "RAW off", style = EdgeCamType.Control, color = if (on) p.onPlate else p.ink) }
    }
}

@Composable
private fun SettingsButton(enabled: Boolean, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.height(48.dp).clip(RoundedCornerShape(18.dp)).clickable(enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
    ) { Text("Settings", style = EdgeCamType.Control, color = LocalPalette.current.ink) }
}

@Composable
private fun Viewfinder(vm: CameraViewModel, ui: CameraUiState) {
    var reticle by remember { mutableStateOf<Offset?>(null) }
    var reticleKey by remember { mutableIntStateOf(0) }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(3f / 4f)
            .clipToBounds()
            .background(Color.Black)
            .pointerInput(ui.mode) {
                var distance = 0f
                detectHorizontalDragGestures(
                    onDragStart = { distance = 0f },
                    onDragEnd = {
                        if (distance < -60.dp.toPx()) vm.switchMode(ui.mode.adjacent(1))
                        if (distance > 60.dp.toPx()) vm.switchMode(ui.mode.adjacent(-1))
                    },
                ) { _, dx -> distance += dx }
            }
            .pointerInput(ui.mode) {
                detectTapGestures { p ->
                    if (ui.mode == CaptureMode.ASTRO) return@detectTapGestures
                    reticle = p
                    reticleKey++
                    vm.focusAt(p.x / size.width, p.y / size.height)
                }
            },
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize().scale(if (ui.mode == CaptureMode.SUPER_RES) 2f else 1f),
            factory = { ctx ->
                TextureView(ctx).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                            vm.setTexture(st)
                        }

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            // Released only once the camera has stopped drawing into it.
                            vm.setTexture(null) { st.release() }
                            return false
                        }

                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                    }
                }
            },
        )
        reticle?.let { pos -> Reticle(pos, reticleKey) { k -> if (reticleKey == k) reticle = null } }
        (ui.shutter as? ShutterState.Unavailable)?.let { s ->
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black)
                    .clickable(role = Role.Button, onClickLabel = "Retry", onClick = vm::retry)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(s.message, style = EdgeCamType.Readout, color = Color.White)
                Text("Tap to retry", style = EdgeCamType.Control, color = Color.White)
            }
        }
    }
}

/** Spec 8 reticle: 64 dp white corner brackets, scale-in 150 ms, fade after 1 s. */
@Composable
private fun Reticle(at: Offset, key: Int, onGone: (Int) -> Unit) {
    val scale = remember(key) { Animatable(1.3f) }
    val alpha = remember(key) { Animatable(1f) }
    LaunchedEffect(key) {
        scale.animateTo(1f, tween(150))
        delay(1000)
        alpha.animateTo(0f, tween(200))
        onGone(key)
    }
    val half = with(LocalDensity.current) { 32.dp.toPx() }
    Canvas(
        modifier = Modifier
            .offset { IntOffset((at.x - half).roundToInt(), (at.y - half).roundToInt()) }
            .size(64.dp)
            .scale(scale.value)
            .alpha(alpha.value),
    ) {
        val w = 2.dp.toPx()
        val arm = size.width * 0.28f
        val s = size.width
        fun corner(x: Float, y: Float, dx: Float, dy: Float) {
            // A dark edge keeps the marks visible over a white scene.
            for ((color, width) in listOf(Color.Black.copy(alpha = 0.6f) to 2 * w, Color.White to w)) {
                drawLine(color, Offset(x, y), Offset(x + dx * arm, y), width, StrokeCap.Square)
                drawLine(color, Offset(x, y), Offset(x, y + dy * arm), width, StrokeCap.Square)
            }
        }
        corner(0f, 0f, 1f, 1f)
        corner(s, 0f, -1f, 1f)
        corner(0f, s, 1f, -1f)
        corner(s, s, -1f, -1f)
    }
}

private fun openPhoto(context: android.content.Context, uri: String) {
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(Uri.parse(uri), "image/jpeg")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        android.widget.Toast.makeText(context, "No app can open the photo", android.widget.Toast.LENGTH_SHORT).show()
    }
}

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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.scale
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
import com.edgecam.app.ui.EdgeCamColors
import com.edgecam.app.ui.EdgeCamType
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay

/** Spec section 8: the full-screen HDR camera (portrait, edge-to-edge). [onOpenDeveloper] runs after the camera closes. */
@Composable
fun CameraScreen(vm: CameraViewModel, onOpenDeveloper: () -> Unit) {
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

    Column(modifier = Modifier.fillMaxSize().background(EdgeCamColors.Background).systemBarsPadding()) {
        TopBar(
            keepRaw = ui.keepRaw,
            supportsRaw = ui.mode.supportsRaw,
            planLabel = ui.planLabel,
            rotation = rotation,
            onToggleRaw = vm::toggleRaw,
            onGear = {
                vm.setActive(false)
                onOpenDeveloper()
            },
        )
        Viewfinder(vm = vm, ui = ui, moments = moments)
        Spacer(Modifier.weight(1f))
        ModeDial(ui.mode, ui.shutter != ShutterState.Capturing, vm::switchMode)
        Row(
            modifier = Modifier.fillMaxWidth().height(120.dp).padding(horizontal = 32.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ThumbnailButton(
                state = ui.thumbnail,
                lastUri = lastPhoto,
                rotation = rotation,
                onOpen = { uri -> openPhoto(context, uri) },
            )
            ShutterButton(
                state = ui.shutter,
                pressCount = moments,
                fraction = ui.captureFraction,
                nightDuration = ui.duration,
                modeLabel = ui.mode.label,
                countdown = ui.countdown,
                onPress = {
                    val started = vm.onShutter()
                    view.performHapticFeedback(
                        if (started) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.REJECT,
                    )
                },
            )
            LensToggle(labels = ui.lensLabels, selected = lens, rotation = rotation, onToggle = vm::switchLens)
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

@Composable
private fun TopBar(keepRaw: Boolean, supportsRaw: Boolean, planLabel: String, rotation: Float, onToggleRaw: () -> Unit, onGear: () -> Unit) {
    Box(modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp)) {
        val pillShape = RoundedCornerShape(14.dp)
        if (supportsRaw) Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .size(width = 64.dp, height = 48.dp)
                .semantics { contentDescription = "Save RAW DNG, ${if (keepRaw) "on" else "off"}" }
                .clickable(role = Role.Switch, onClick = onToggleRaw),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .clip(pillShape)
                    .then(if (keepRaw) Modifier.border(1.dp, EdgeCamColors.Amber, pillShape) else Modifier)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .rotate(rotation),
            ) {
                Text(
                    "RAW",
                    style = EdgeCamType.TopBar,
                    color = if (keepRaw) EdgeCamColors.Amber else EdgeCamColors.TextSecondary,
                )
            }
        }
        Text(
            planLabel,
            style = EdgeCamType.TopBar,
            color = EdgeCamColors.TextPrimary,
            modifier = Modifier.align(Alignment.Center).rotate(rotation),
        )
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .size(48.dp)
                .semantics { contentDescription = "Developer tools" }
                .clickable(role = Role.Button, onClick = onGear),
            contentAlignment = Alignment.Center,
        ) {
            GearIcon(Modifier.size(24.dp).rotate(rotation))
        }
    }
}

@Composable
private fun GearIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val c = center
        val r = size.minDimension / 2
        val stroke = r * 0.18f
        drawCircle(EdgeCamColors.TextPrimary, radius = r * 0.42f, center = c, style = Stroke(stroke))
        drawCircle(EdgeCamColors.TextPrimary, radius = r * 0.68f, center = c, style = Stroke(stroke))
        for (i in 0 until 8) {
            val a = Math.toRadians(i * 45.0)
            val inner = Offset(c.x + (r * 0.68f) * cos(a).toFloat(), c.y + (r * 0.68f) * sin(a).toFloat())
            val outer = Offset(c.x + (r * 0.98f) * cos(a).toFloat(), c.y + (r * 0.98f) * sin(a).toFloat())
            drawLine(EdgeCamColors.TextPrimary, inner, outer, strokeWidth = stroke * 1.4f, cap = StrokeCap.Butt)
        }
    }
}

@Composable
private fun Viewfinder(vm: CameraViewModel, ui: CameraUiState, moments: Int) {
    val dim = remember { Animatable(0f) }
    LaunchedEffect(moments) {
        if (moments == 0) return@LaunchedEffect
        // Spec 8 shutter moment: dim to 60% black for 100 ms; no white flash, the frames were already taken.
        dim.snapTo(0.6f)
        delay(100)
        dim.snapTo(0f)
    }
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
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = dim.value)))
        reticle?.let { pos -> Reticle(pos, reticleKey) { k -> if (reticleKey == k) reticle = null } }
        ui.countdown?.let { time ->
            Text("Hold still · $time", color = Color.White, style = EdgeCamType.TopBar,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp)
                    .background(Color.Black.copy(alpha = 0.75f), RoundedCornerShape(20.dp))
                    .padding(horizontal = 18.dp, vertical = 10.dp))
        }
        StatusChips(ui.chips, Modifier.align(Alignment.TopCenter).padding(top = 8.dp))
        (ui.shutter as? ShutterState.Unavailable)?.let { s ->
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(EdgeCamColors.ErrorFill)
                    .clickable(role = Role.Button, onClickLabel = "Retry", onClick = vm::retry)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(s.message, style = EdgeCamType.TopBar, color = EdgeCamColors.ErrorText)
                Text("Tap to retry", style = EdgeCamType.Chip, color = EdgeCamColors.TextSecondary)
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
            drawLine(Color.White, Offset(x, y), Offset(x + dx * arm, y), w)
            drawLine(Color.White, Offset(x, y), Offset(x, y + dy * arm), w)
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

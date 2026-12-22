package com.edgecam.app.camera

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.edgecam.app.ui.Darkroom
import com.edgecam.app.ui.EdgeCamType
import com.edgecam.app.ui.LocalPalette
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The burst, drawn around the shutter: one mark for every frame the next photo will use, and a longer last mark for the
 * long HDR exposure. While capturing, a mark thickens when its frame arrives and the disc counts down the seconds left.
 * [pressCount] changes at every accepted press and drives the press pulse.
 */
@Composable
fun ShutterButton(
    state: ShutterState,
    pressCount: Int,
    frames: Int,
    longFrame: Boolean,
    rotation: Float,
    onPress: () -> Unit,
    modifier: Modifier = Modifier,
    modeLabel: String = "HDR",
    fraction: Float? = null,
    duration: String? = null,
    countdown: String? = null,
) {
    val p = LocalPalette.current
    // A filled disc would be the brightest thing in a dark sky scene, so Astro gets an open ring.
    val openRing = p == Darkroom
    val scale = remember { Animatable(1f) }
    LaunchedEffect(pressCount) {
        if (pressCount == 0) return@LaunchedEffect
        scale.animateTo(0.88f, tween(80))
        scale.animateTo(1f, tween(120))
    }
    val unavailable = state is ShutterState.Unavailable
    val capturing = state == ShutterState.Capturing
    val description = when (state) {
        ShutterState.Ready -> duration?.let { "Take $modeLabel photo, about ${it.removeSuffix(" s")} seconds" } ?: "Take $modeLabel photo"
        ShutterState.Capturing -> (countdown ?: duration)?.let { "Hold still, ${it.removeSuffix(" s")} seconds" } ?: "Taking $modeLabel photo"
        is ShutterState.Blocked ->
            if (state.reason == CameraUiLogic.PROCESSING_PREVIOUS) "Shutter unavailable: processing the previous photo"
            else "Shutter unavailable: ${state.reason.lowercase()}"
        is ShutterState.Unavailable -> "Shutter unavailable: ${state.message}"
    }
    Box(
        modifier = modifier
            .size(104.dp)
            .semantics {
                contentDescription = description
                if (unavailable) disabled()
                if (capturing && fraction != null) progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
            }
            .clickable(
                enabled = !unavailable,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onPress,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val arrived = if (!capturing) 0 else fraction?.let { (it * frames).roundToInt() } ?: frames
            val marks = frames + if (longFrame) 1 else 0
            for (i in 0 until marks) {
                val a = 2 * Math.PI * i / marks - Math.PI / 2
                val lit = capturing && (i < arrived || fraction == null)
                val from = 41.dp.toPx()
                val to = (if (longFrame && i == marks - 1) 52.dp else 48.dp).toPx()
                fun at(r: Float) = Offset(center.x + r * cos(a).toFloat(), center.y + r * sin(a).toFloat())
                drawLine(p.ink, at(from), at(to), strokeWidth = (if (lit) 6.dp else 2.dp).toPx(), cap = StrokeCap.Butt)
            }
            val r = 34.dp.toPx() * scale.value
            if (openRing || state is ShutterState.Blocked || unavailable) drawCircle(p.ink, r - 1.5.dp.toPx(), style = Stroke(3.dp.toPx()))
            else drawCircle(p.ink, r)
        }
        when {
            capturing && countdown != null -> Text(
                countdown.removeSuffix(" s"), style = EdgeCamType.Countdown,
                color = if (openRing) p.ink else p.onPlate, modifier = Modifier.rotate(rotation),
            )
            state is ShutterState.Blocked -> CircularProgressIndicator(Modifier.size(24.dp), color = p.ink, strokeWidth = 3.dp)
        }
    }
}

package com.edgecam.app.camera

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.edgecam.app.ui.EdgeCamColors

/**
 * Spec 8 shutter: 76 dp, 3 dp white ring, 62 dp white disc. Capturing: disc at 50% with an amber arc sweeping the ring.
 * Blocked: grey disc and a small spinner. Unavailable: outline only, disabled. [pressCount] changes at every accepted
 * press and drives the 0.9 scale pulse (80 ms down, 120 ms back).
 */
@Composable
fun ShutterButton(state: ShutterState, pressCount: Int, onPress: () -> Unit, modifier: Modifier = Modifier,
    modeLabel: String = "HDR", fraction: Float? = null, nightDuration: String? = null, countdown: String? = null,
) {
    val scale = remember { Animatable(1f) }
    LaunchedEffect(pressCount) {
        if (pressCount == 0) return@LaunchedEffect
        scale.animateTo(0.9f, tween(80))
        scale.animateTo(1f, tween(120))
    }
    val sweep = rememberInfiniteTransition(label = "sweep").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
        label = "sweepAngle",
    )
    val unavailable = state is ShutterState.Unavailable
    val description = when (state) {
        ShutterState.Ready -> nightDuration?.let { "Take $modeLabel photo, about ${it.removeSuffix(" s")} seconds" } ?: "Take $modeLabel photo"
        ShutterState.Capturing -> (countdown ?: nightDuration)?.let { "Hold still, ${it.removeSuffix(" s")} seconds" } ?: "Taking $modeLabel photo"
        is ShutterState.Blocked ->
            if (state.reason == CameraUiLogic.PROCESSING_PREVIOUS) "Shutter unavailable: processing the previous photo"
            else "Shutter unavailable: ${state.reason.lowercase()}"
        is ShutterState.Unavailable -> "Shutter unavailable: ${state.message}"
    }
    Box(
        modifier = modifier
            .size(76.dp)
            .semantics {
                contentDescription = description
                if (unavailable) disabled()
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
        Canvas(modifier = Modifier.size(76.dp)) {
            val ring = 3.dp.toPx()
            drawCircle(Color.White, radius = size.minDimension / 2 - ring / 2, style = Stroke(ring))
            if (state is ShutterState.Capturing) {
                drawArc(
                    color = EdgeCamColors.Amber,
                    startAngle = if (fraction == null) sweep.value - 90f else -90f,
                    sweepAngle = fraction?.let { 360f * it } ?: 90f,
                    useCenter = false,
                    topLeft = androidx.compose.ui.geometry.Offset(ring / 2, ring / 2),
                    size = androidx.compose.ui.geometry.Size(size.width - ring, size.height - ring),
                    style = Stroke(ring),
                )
            }
        }
        if (!unavailable) {
            Canvas(modifier = Modifier.size(62.dp).scale(scale.value)) {
                val color = when (state) {
                    ShutterState.Capturing -> Color.White.copy(alpha = 0.5f)
                    is ShutterState.Blocked -> EdgeCamColors.BlockedDisc
                    else -> Color.White
                }
                drawCircle(color)
            }
        }
        if (state is ShutterState.Blocked) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                color = Color.White,
                strokeWidth = 2.dp,
            )
        }
    }
}

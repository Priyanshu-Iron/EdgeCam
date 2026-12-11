package com.edgecam.app.camera

import android.graphics.Bitmap
import android.net.Uri
import android.util.Size
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.edgecam.app.ui.EdgeCamColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Spec 8 thumbnail: 52 dp circle with the last saved photo (MediaStore thumbnail); an amber indeterminate arc
 * (1.2 s per turn) while jobs are queued or running, with a count badge above one. Tapping opens the photo.
 * [lastUri] is the newest saved photo even while new jobs run.
 */
@Composable
fun ThumbnailButton(
    state: ThumbState,
    lastUri: String?,
    rotation: Float,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(lastUri) {
        bitmap = lastUri?.let { uri ->
            withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.loadThumbnail(Uri.parse(uri), Size(156, 156), null) }.getOrNull()
            }
        }
    }
    val turn = rememberInfiniteTransition(label = "thumbTurn").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1200, easing = LinearEasing), RepeatMode.Restart),
        label = "thumbAngle",
    )
    Box(
        modifier = modifier
            .size(52.dp)
            .semantics { contentDescription = "Open last photo" }
            .clickable(enabled = lastUri != null, role = Role.Button) { lastUri?.let(onOpen) },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.size(46.dp).clip(CircleShape).background(EdgeCamColors.Surface).rotate(rotation),
            contentAlignment = Alignment.Center,
        ) {
            bitmap?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(46.dp),
                )
            }
            if (state is ThumbState.Failed && bitmap == null) {
                Text("!", color = EdgeCamColors.ErrorText, fontSize = 18.sp)
            }
        }
        if (state is ThumbState.Processing) {
            Canvas(modifier = Modifier.size(52.dp)) {
                val w = 2.dp.toPx()
                drawArc(
                    color = EdgeCamColors.Amber,
                    startAngle = turn.value,
                    sweepAngle = 100f,
                    useCenter = false,
                    topLeft = androidx.compose.ui.geometry.Offset(w / 2, w / 2),
                    size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w),
                    style = Stroke(w),
                )
            }
            if (state.count > 1) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(EdgeCamColors.Amber),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "${state.count}",
                        color = Color.Black,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(0.dp).rotate(rotation),
                    )
                }
            }
        }
    }
}

package com.edgecam.app.camera

import android.graphics.Bitmap
import android.net.Uri
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.edgecam.app.ui.EdgeCamType
import com.edgecam.app.ui.LocalPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The last saved photo as a small print. While photos are being processed a plate on it shows a spinner and how many
 * are left. Tapping opens the photo. [lastUri] is the newest saved photo even while new jobs run.
 */
@Composable
fun ThumbnailButton(state: ThumbState, lastUri: String?, rotation: Float, onOpen: (String) -> Unit, modifier: Modifier = Modifier) {
    val p = LocalPalette.current
    val context = LocalContext.current
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(lastUri) {
        bitmap = lastUri?.let { uri ->
            withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.loadThumbnail(Uri.parse(uri), Size(192, 192), null) }.getOrNull()
            }
        }
    }
    val shape = RoundedCornerShape(4.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(60.dp)
            .clip(shape)
            .border(2.dp, p.ink, shape)
            .semantics {
                contentDescription = if (lastUri == null) "No photo yet" else "Open last photo"
                if (state is ThumbState.Processing) stateDescription = "Processing ${state.count}"
            }
            .clickable(enabled = lastUri != null, role = Role.Button) { lastUri?.let(onOpen) },
    ) {
        bitmap?.let {
            Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().padding(2.dp).rotate(rotation))
        }
        if (state is ThumbState.Failed && bitmap == null) Text("!", style = EdgeCamType.Countdown, color = p.ink)
        if (state is ThumbState.Processing) Row(
            Modifier.background(p.plate, RoundedCornerShape(12.dp)).padding(horizontal = 8.dp, vertical = 4.dp).rotate(rotation),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(Modifier.size(14.dp), color = p.onPlate, strokeWidth = 2.dp)
            Text("${state.count}", style = EdgeCamType.Badge, color = p.onPlate)
        }
    }
}

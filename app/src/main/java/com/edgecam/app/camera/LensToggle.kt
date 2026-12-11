package com.edgecam.app.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.edgecam.app.ui.EdgeCamColors
import com.edgecam.app.ui.EdgeCamType

/**
 * Spec 8 lens toggle: 52 dp, shown only when an ultrawide exists ([labels] has two entries, main first). It shows the
 * label of the lens in use; a tap switches to the other one (the session is reopened).
 */
@Composable
fun LensToggle(labels: List<String>, selected: Int, rotation: Float, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    if (labels.size < 2) {
        Box(modifier.size(52.dp))
        return
    }
    val current = labels[selected.coerceIn(0, labels.size - 1)]
    val next = (selected + 1) % labels.size
    val description = if (next == 0) "Switch to main camera, ${labels[0]}" else "Switch to ultrawide, ${labels[next]}"
    Box(
        modifier = modifier
            .size(52.dp)
            .clip(CircleShape)
            .background(EdgeCamColors.Surface)
            .semantics { contentDescription = description }
            .clickable(role = Role.Button, onClick = onToggle),
        contentAlignment = Alignment.Center,
    ) {
        Text(current, style = EdgeCamType.Lens, color = EdgeCamColors.TextPrimary, modifier = Modifier.rotate(rotation))
    }
}

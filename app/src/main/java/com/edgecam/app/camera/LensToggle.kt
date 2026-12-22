package com.edgecam.app.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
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
import com.edgecam.app.ui.EdgeCamType
import com.edgecam.app.ui.LocalPalette

/**
 * Both lenses side by side, widest first; [labels] has the main camera first. Shown only when an ultrawide exists.
 * Choosing the other lens reopens the session.
 */
@Composable
fun LensToggle(labels: List<String>, selected: Int, rotation: Float, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    if (labels.size < 2) return
    val p = LocalPalette.current
    Row(modifier.border(2.dp, p.ink, CircleShape).selectableGroup()) {
        for (i in labels.indices.reversed()) {
            val active = i == selected
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(48.dp).clip(CircleShape).background(if (active) p.plate else p.deck)
                    .selectable(active, role = Role.RadioButton) { if (!active) onToggle() }
                    .semantics { contentDescription = if (i == 0) "Main camera, ${labels[i]}" else "Ultrawide camera, ${labels[i]}" },
            ) {
                Text(labels[i], style = EdgeCamType.Control, color = if (active) p.onPlate else p.ink, modifier = Modifier.rotate(rotation))
            }
        }
    }
}

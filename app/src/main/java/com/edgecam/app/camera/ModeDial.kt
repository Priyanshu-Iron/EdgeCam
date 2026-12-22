package com.edgecam.app.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.edgecam.app.ui.EdgeCamType
import com.edgecam.app.ui.LocalPalette

/** All modes, always visible. The selected one is a filled plate. */
@Composable
fun ModeDial(selected: CaptureMode, enabled: Boolean, onSelect: (CaptureMode) -> Unit, modifier: Modifier = Modifier) {
    val p = LocalPalette.current
    Row(modifier.fillMaxWidth().selectableGroup()) {
        for (mode in CaptureMode.entries) {
            val active = mode == selected
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.weight(if (mode == CaptureMode.SUPER_RES) 1.4f else 1f).height(48.dp)
                    .clip(RoundedCornerShape(24.dp)).selectable(active, enabled, Role.Tab) { onSelect(mode) },
            ) {
                if (active) Box(Modifier.fillMaxWidth().height(36.dp).background(p.plate, RoundedCornerShape(18.dp)))
                Text(mode.label, maxLines = 1, style = EdgeCamType.Control, color = if (active) p.onPlate else p.ink)
            }
        }
    }
}

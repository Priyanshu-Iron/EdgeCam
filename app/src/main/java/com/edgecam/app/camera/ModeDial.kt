package com.edgecam.app.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.edgecam.app.ui.EdgeCamColors
import com.edgecam.app.ui.EdgeCamType

@Composable
fun ModeDial(selected: CaptureMode, enabled: Boolean, onSelect: (CaptureMode) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        for (mode in CaptureMode.entries) {
            val active = mode == selected
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.weight(if (mode == CaptureMode.SUPER_RES) 1.45f else 1f).height(48.dp).clip(CircleShape)
                    .selectable(active, enabled, Role.Tab) { onSelect(mode) },
            ) {
                Text(mode.label.uppercase(), maxLines = 1, style = EdgeCamType.ModeDial,
                    color = if (active) EdgeCamColors.TextPrimary else EdgeCamColors.TextSecondary)
                Spacer(Modifier.height(4.dp))
                Box(Modifier.size(4.dp).clip(CircleShape).background(if (active) EdgeCamColors.Amber else Color.Transparent))
            }
        }
    }
}

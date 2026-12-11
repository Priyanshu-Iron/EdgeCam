package com.edgecam.app.camera

import androidx.compose.foundation.background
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.edgecam.app.ui.EdgeCamColors
import com.edgecam.app.ui.EdgeCamType

/** Spec 8 mode dial: one entry, "HDR", with a 4 dp amber dot under it. Nothing is shown before it works. */
@Composable
fun ModeDial(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxWidth().height(40.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.semantics { contentDescription = "Mode: HDR, selected" },
        ) {
            Text("HDR", style = EdgeCamType.ModeDial, color = EdgeCamColors.TextPrimary)
            Spacer(Modifier.height(4.dp))
            Box(Modifier.size(4.dp).clip(CircleShape).background(EdgeCamColors.Amber))
        }
    }
}

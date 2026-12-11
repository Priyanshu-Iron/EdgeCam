package com.edgecam.app.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.edgecam.app.ui.EdgeCamColors
import com.edgecam.app.ui.EdgeCamType

/**
 * Spec 8 chips: 28 dp, amber 1 dp outline on #1F1F1F at 85%; at most two, then "+n". The text says what is true, so no
 * state is carried by colour alone.
 */
@Composable
fun StatusChips(chips: List<String>, modifier: Modifier = Modifier) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CameraUiLogic.visibleChips(chips).forEach { Chip(it) }
    }
}

@Composable
private fun Chip(text: String) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = Modifier
            .height(28.dp)
            .clip(shape)
            .background(EdgeCamColors.ChipFill)
            .border(1.dp, EdgeCamColors.Amber, shape)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = EdgeCamType.Chip, color = EdgeCamColors.TextPrimary)
    }
}

package com.edgecam.app.camera

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.edgecam.app.ui.EdgeCamType
import com.edgecam.app.ui.LocalPalette

/** Above the picture, where the thumb does not reach: what the next photo will be, and one thing worth knowing. */
@Composable
fun Readout(plan: String, notice: String?, modifier: Modifier = Modifier) {
    val ink = LocalPalette.current.ink
    Row(
        modifier.fillMaxWidth().height(44.dp).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(plan, style = EdgeCamType.Readout, color = ink, maxLines = 1)
        Text(notice.orEmpty(), style = EdgeCamType.Readout, color = ink, maxLines = 1, textAlign = TextAlign.End,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
    }
}

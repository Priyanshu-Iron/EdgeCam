package com.edgecam.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Spec section 8 colours: black, white and one warm accent. */
object EdgeCamColors {
    val Background = Color(0xFF000000)
    val Surface = Color(0xFF0E0E0E)
    val TextPrimary = Color(0xFFF2F2F2)
    val TextSecondary = Color(0xFF9E9E9E)
    val Amber = Color(0xFFFFB547)
    val ChipFill = Color(0xD91F1F1F) // #1F1F1F at 85% opacity
    val ErrorFill = Color(0xFF1F1F1F)
    val ErrorText = Color(0xFFFF6B5E)
    val BlockedDisc = Color(0xFF5A5A5A)
}

/** Spec section 8 type: the system sans (Roboto on this phone). */
object EdgeCamType {
    val TopBar = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
    val Chip = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium)
    val ModeDial = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.5.sp)
    val Lens = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
}

@Composable
fun EdgeCamTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = EdgeCamColors.Amber,
            onPrimary = EdgeCamColors.Background,
            background = EdgeCamColors.Background,
            onBackground = EdgeCamColors.TextPrimary,
            surface = EdgeCamColors.Surface,
            onSurface = EdgeCamColors.TextPrimary,
            onSurfaceVariant = EdgeCamColors.TextSecondary,
            error = EdgeCamColors.ErrorText,
        ),
        content = content,
    )
}

package com.edgecam.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.edgecam.app.R

/**
 * Three materials. By day the controls sit on an 18% grey card, a neutral surround that does not tint how the picture is
 * judged and stays readable in sunlight. Night is black and still neutral, for lit streets. Astro is a darkroom: black
 * with safelight red, to spare dark-adapted eyes. None has dimmed text; state is shown by a filled plate and by words,
 * never by colour alone.
 */
@Immutable
data class EdgeCamPalette(
    val dark: Boolean,
    /** Behind the camera controls. */
    val deck: Color,
    /** Behind settings text. */
    val page: Color,
    val ink: Color,
    /** Fill and text of the selected or active control. */
    val plate: Color,
    val onPlate: Color,
    val error: Color,
)

val GreyCard = EdgeCamPalette(false, Color(0xFF777777), Color(0xFFD9D9D9), Color.Black, Color.Black, Color.White, Color(0xFF8C1D18))
val NightDeck = EdgeCamPalette(true, Color.Black, Color.Black, Color(0xFFE6E6E6), Color(0xFFE6E6E6), Color.Black, Color(0xFFFFB4A8))
val Darkroom = EdgeCamPalette(true, Color.Black, Color.Black, Color(0xFFFF7A66), Color(0xFFFF7A66), Color.Black, Color(0xFFFFC2B8))

val LocalPalette = staticCompositionLocalOf { GreyCard }

@OptIn(ExperimentalTextApi::class)
private fun engraved(weight: Int) =
    Font(R.font.national_park, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)))

/** National Park (SIL OFL 1.1): letterforms from routed signs, close to the engraving on a lens barrel. */
val Engraved = FontFamily(engraved(400), engraved(500), engraved(600), engraved(700))

object EdgeCamType {
    private val base = TextStyle(fontFamily = Engraved, fontFeatureSettings = "tnum")
    val Readout = base.copy(fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
    val Control = base.copy(fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
    val Countdown = base.copy(fontSize = 32.sp, lineHeight = 36.sp, fontWeight = FontWeight.SemiBold)
    val Badge = base.copy(fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.Bold)
}

private val EngravedTypography = Typography().run {
    fun TextStyle.engraved() = copy(fontFamily = Engraved, letterSpacing = 0.sp)
    copy(
        titleLarge = titleLarge.engraved().copy(fontSize = 24.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = titleMedium.engraved().copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
        titleSmall = titleSmall.engraved().copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
        bodyLarge = bodyLarge.engraved().copy(fontSize = 17.sp),
        bodyMedium = bodyMedium.engraved().copy(fontSize = 16.sp, lineHeight = 22.sp),
        bodySmall = bodySmall.engraved().copy(fontSize = 14.sp, lineHeight = 20.sp),
        labelLarge = labelLarge.engraved().copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
        labelMedium = labelMedium.engraved().copy(fontSize = 14.sp),
        labelSmall = labelSmall.engraved().copy(fontSize = 13.sp),
    )
}

@Composable
fun EdgeCamTheme(palette: EdgeCamPalette = GreyCard, content: @Composable () -> Unit) {
    val p = palette
    val scheme = (if (p.dark) darkColorScheme() else lightColorScheme()).copy(
        primary = p.plate, onPrimary = p.onPlate,
        secondaryContainer = p.plate, onSecondaryContainer = p.onPlate,
        background = p.page, onBackground = p.ink,
        surface = p.page, onSurface = p.ink, onSurfaceVariant = p.ink,
        surfaceContainerHighest = p.page, surfaceVariant = p.page, surfaceContainerLow = p.page,
        outline = p.ink, outlineVariant = p.ink.copy(alpha = 0.4f), error = p.error,
    )
    CompositionLocalProvider(LocalPalette provides p) {
        MaterialTheme(colorScheme = scheme, typography = EngravedTypography, content = content)
    }
}

package com.edgecam.core.hdr

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

object ZoomLabel {
    /** ratio = (focal / sensorWidth) / (refFocal / refSensorWidth); "1x" when within 0.05 of an integer, else one decimal. */
    fun label(focalMm: Float, sensorWidthMm: Float, refFocalMm: Float, refSensorWidthMm: Float): String {
        val ratio = (focalMm / sensorWidthMm) / (refFocalMm / refSensorWidthMm)
        val n = ratio.roundToInt()
        return if (n >= 1 && abs(ratio - n) < 0.05f) "${n}x" else String.format(Locale.ROOT, "%.1fx", ratio)
    }
}

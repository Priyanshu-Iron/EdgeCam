package com.edgecam.core.color

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class DngColorInfo(
    val colorMatrix1: List<Double>?,
    val colorMatrix2: List<Double>?,
    val forwardMatrix1: List<Double>?,
    val forwardMatrix2: List<Double>?,
    val calibrationIlluminant1: Int,
    val calibrationIlluminant2: Int,
    val defaultCropOrigin: List<Int>,
    val defaultCropSize: List<Int>,
    val make: String,
    val model: String,
    val uniqueCameraModel: String,
)

object DngColor {
    private val json = Json { encodeDefaults = true; explicitNulls = true }

    /** 9 numerator/denominator pairs, row-major. */
    fun matrix(rationals: List<Pair<Int, Int>>): List<Double> = rationals.map { (n, d) -> n.toDouble() / d }

    /** DngCreator's 8-pixel margin when both sides > 16, else (0, 0) and full size. */
    fun crop(width: Int, height: Int): Pair<List<Int>, List<Int>> =
        if (width > 16 && height > 16) listOf(8, 8) to listOf(width - 16, height - 16)
        else listOf(0, 0) to listOf(width, height)

    fun uniqueCameraModel(model: String, manufacturer: String, brand: String): String = "$model-$manufacturer-$brand"

    fun toJson(info: DngColorInfo): String = json.encodeToString(DngColorInfo.serializer(), info)
}

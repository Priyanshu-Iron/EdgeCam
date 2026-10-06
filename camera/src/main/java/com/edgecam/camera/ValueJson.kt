package com.edgecam.camera

import android.graphics.Rect
import android.hardware.camera2.params.BlackLevelPattern
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.StreamConfigurationMap
import android.util.Range
import android.util.Rational
import android.util.Size
import android.util.SizeF
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Converts Camera2 values to JSON. Never throws: anything unrecognised becomes its toString(). */
object ValueJson {
    fun toJson(value: Any?): JsonElement = try {
        convert(value)
    } catch (e: Exception) {
        JsonPrimitive(value.toString())
    }

    private fun convert(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is Char -> JsonPrimitive(value.toString())
        is ByteArray -> JsonArray(value.map { JsonPrimitive(it.toInt() and 0xFF) })
        is ShortArray -> JsonArray(value.map { JsonPrimitive(it) })
        is IntArray -> JsonArray(value.map { JsonPrimitive(it) })
        is LongArray -> JsonArray(value.map { JsonPrimitive(it) })
        is FloatArray -> JsonArray(value.map { JsonPrimitive(it) })
        is DoubleArray -> JsonArray(value.map { JsonPrimitive(it) })
        is BooleanArray -> JsonArray(value.map { JsonPrimitive(it) })
        is Array<*> -> JsonArray(value.map { toJson(it) })
        is Range<*> -> JsonArray(listOf(toJson(value.lower), toJson(value.upper)))
        is Size -> JsonArray(listOf(JsonPrimitive(value.width), JsonPrimitive(value.height)))
        is SizeF -> JsonArray(listOf(JsonPrimitive(value.width), JsonPrimitive(value.height)))
        is Rational -> JsonObject(
            mapOf("numerator" to JsonPrimitive(value.numerator), "denominator" to JsonPrimitive(value.denominator)),
        )
        is Rect -> JsonArray(listOf(value.left, value.top, value.right, value.bottom).map { JsonPrimitive(it) })
        is ColorSpaceTransform -> {
            val elements = arrayOfNulls<Rational>(9)
            value.copyElements(elements, 0)
            JsonArray(elements.map { JsonPrimitive(it!!.toDouble()) })
        }
        is BlackLevelPattern -> {
            val levels = IntArray(4)
            value.copyTo(levels, 0)
            JsonArray(levels.map { JsonPrimitive(it) })
        }
        is StreamConfigurationMap -> streamConfigurations(value)
        else -> JsonPrimitive(value.toString())
    }

    private fun streamConfigurations(map: StreamConfigurationMap): JsonObject =
        JsonObject(
            map.outputFormats.sorted().associate { format ->
                val sizes = map.getOutputSizes(format).orEmpty()
                format.toString() to JsonArray(
                    sizes.map { size ->
                        JsonObject(
                            mapOf(
                                "w" to JsonPrimitive(size.width),
                                "h" to JsonPrimitive(size.height),
                                "minFrameDurationNs" to JsonPrimitive(map.getOutputMinFrameDuration(format, size)),
                                "stallNs" to JsonPrimitive(map.getOutputStallDuration(format, size)),
                            ),
                        )
                    },
                )
            },
        )
}

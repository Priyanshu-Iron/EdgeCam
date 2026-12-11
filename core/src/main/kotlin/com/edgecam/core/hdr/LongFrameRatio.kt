package com.edgecam.core.hdr

import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The long/base exposure ratio check of the pipeline (BracketParams.minRatio, refused as "long frame ratio below"),
 * done before the pipeline sees the burst so a ratio below the minimum drops the long frame instead of the photo
 * (final review I1). The camera checks it at the press against the ring frames it will use; the runner checks the
 * manifest again before prepare.
 */
object LongFrameRatio {
    /** The pipeline's default bracket.minRatio; also [HdrTuning.keepLongRatio]. */
    const val DEFAULT_MIN_RATIO = 1.5

    /** Every warning about a long frame left out for its ratio starts with this. */
    const val DROPPED_PREFIX = "long frame dropped: "

    /** long / base exposure-times-ISO; NaN when any value is not positive (the pipeline refuses those too). */
    fun ratio(longExposureNs: Long, longIso: Int, baseExposureNs: Long, baseIso: Int): Double {
        if (longExposureNs <= 0 || longIso <= 0 || baseExposureNs <= 0 || baseIso <= 0) return Double.NaN
        return (longExposureNs.toDouble() * longIso) / (baseExposureNs.toDouble() * baseIso)
    }

    /** True when the pipeline would refuse [ratio] (NaN included). */
    fun tooLow(ratio: Double, minRatio: Double = DEFAULT_MIN_RATIO): Boolean = !(ratio >= minRatio)

    fun droppedWarning(ratio: Double, minRatio: Double = DEFAULT_MIN_RATIO): String =
        DROPPED_PREFIX + "exposure ratio " + (if (ratio.isNaN()) "undefined" else fmt(ratio)) + " below " + fmt(minRatio)

    /** The warning for a long frame of [long] against base frames at ([baseExposureNs], [baseIso]), or null to keep it. */
    fun check(long: ExposurePart, baseExposureNs: Long, baseIso: Int, minRatio: Double = DEFAULT_MIN_RATIO): String? {
        val r = ratio(long.exposureNs, long.iso, baseExposureNs, baseIso)
        return if (tooLow(r, minRatio)) droppedWarning(r, minRatio) else null
    }

    /** bracket.minRatio of a params JSON, else [DEFAULT_MIN_RATIO]. */
    fun minRatioOf(params: JsonObject): Double =
        ((params["bracket"] as? JsonObject)?.get("minRatio") as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_MIN_RATIO

    /**
     * Manifest JSON (burst.json): the index of the long frame the pipeline would use (complete, not dropped) and its
     * ratio against the base frame with the largest exposure product (the most conservative; base frames agree within
     * 1% or the pipeline refuses them anyway). Null when there is no usable long frame or no base frame.
     */
    fun manifestRatio(manifest: JsonObject): Pair<Int, Double>? {
        val frames = manifest["frames"] as? JsonArray ?: return null
        var longIndex = -1
        var longProduct = Double.NaN
        val baseProducts = ArrayList<Double>()
        frames.forEachIndexed { i, el ->
            val f = el as? JsonObject ?: return@forEachIndexed
            if (bool(f, "dropped") == true || bool(f, "complete") == false) return@forEachIndexed
            val e = (f["exposureTimeNs"] as? JsonPrimitive)?.longOrNull ?: 0L
            val iso = (f["iso"] as? JsonPrimitive)?.longOrNull ?: 0L
            val product = if (e > 0 && iso > 0) e.toDouble() * iso else Double.NaN
            if ((f["bracketRole"] as? JsonPrimitive)?.contentOrNull == "long") {
                if (longIndex < 0) {
                    longIndex = i
                    longProduct = product
                }
            } else {
                baseProducts += product
            }
        }
        if (longIndex < 0 || baseProducts.isEmpty()) return null
        // NaN wins: an unusable base frame makes the ratio undefined (the pipeline would refuse it too).
        val maxBase = if (baseProducts.any { it.isNaN() }) Double.NaN else baseProducts.max()
        return longIndex to (longProduct / maxBase)
    }

    /** The manifest without frame [index] (the memory path: buffers are dropped alongside). */
    fun withoutFrame(manifest: JsonObject, index: Int): JsonObject {
        val frames = manifest["frames"] as JsonArray
        return JsonObject(manifest + ("frames" to JsonArray(frames.filterIndexed { i, _ -> i != index })))
    }

    /** The manifest with frame [index] marked dropped (the folder path: the loader skips dropped frames). */
    fun withFrameDropped(manifest: JsonObject, index: Int): JsonObject {
        val frames = manifest["frames"] as JsonArray
        val changed = frames.mapIndexed { i, f ->
            if (i == index) JsonObject((f as JsonObject) + ("dropped" to JsonPrimitive(true))) else f
        }
        return JsonObject(manifest + ("frames" to JsonArray(changed)))
    }

    private fun bool(f: JsonObject, key: String) = (f[key] as? JsonPrimitive)?.booleanOrNull

    private fun fmt(x: Double) = String.format(Locale.ROOT, "%.2f", x)
}

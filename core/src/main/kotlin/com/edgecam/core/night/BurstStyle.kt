package com.edgecam.core.night

import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.HdrParams
import com.edgecam.core.hdr.SensorLimits
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.roundToLong

/** Additional post-shutter modes use the same metered viewfinder and pooled RAW transport. */
@Serializable
enum class BurstStyle(val jobMode: String) {
    NIGHT("night"), SUPER_RES("superRes2x"), ASTRO("astro");

    fun adapt(metered: NightPlan, limits: SensorLimits, settings: NightSettings): NightPlan {
        if (this == NIGHT) return metered
        val astro = this == ASTRO
        val cap = minOf(limits.exposureMaxNs, if (astro) 250_000_000L else 16_666_667L)
            .coerceAtLeast(limits.exposureMinNs)
        // Allow room for bright stars. In daylight reduce exposure instead of clipping at minimum ISO.
        val product = if (astro) metered.autoProduct * 0.5 else metered.frame.product
        val duration = (product / limits.isoMin).roundToLong().coerceIn(limits.exposureMinNs, cap)
        val iso = (product / duration).roundToLong().coerceIn(limits.isoMin.toLong(), limits.isoMax.toLong()).toInt()
        val period = maxOf(duration, limits.rawMinFrameDurationNs)
        val count = minOf(settings.sanitized().maxFrames, if (astro) 12 else 8)
        return metered.copy(style = this, frame = ExposurePart(duration, iso), frameDurationNs = period,
            frames = count, captureNs = period * count, motionLimited = false,
            exposureLimited = product > duration.toDouble() * limits.isoMax)
    }

    fun params(settings: NightSettings, gainMap: Boolean): String {
        if (this == NIGHT) return NightParams.paramsJson(settings, settings.keepRaw, gainMap)
        val astro = this == ASTRO
        return buildJsonObject {
            put("reconstruction", jobMode)
            put("memoryBudgetBytes", HdrParams.MEMORY_BUDGET_BYTES)
            put("maxFrames", minOf(settings.sanitized().maxFrames, if (astro) 12 else 8))
            put("produceLinear", false)
            put("bracket", buildJsonObject { put("enabled", false) })
            put("gainMap", buildJsonObject { put("enabled", gainMap) })
            if (!astro) {
                put("referenceRule", "sharpestAll")
                put("blurRescue", buildJsonObject { put("enabled", settings.blurRescue) })
            }
            put("finish", buildJsonObject {
                put("sharpenAmount", if (astro) 0.18 else 0.35)
                put("contrast", if (astro) 0.15 else 0.18)
                if (astro) {
                    put("brightnessRule", "logAverage")
                    put("maxAutoGain", 48)
                    put("compression", 5)
                    put("night", buildJsonObject {
                        put("enabled", true)
                        put("key", 0.08)
                        put("blackMax", 0.004)
                        put("chromaSigma", 1.2)
                    })
                }
            })
        }.toString()
    }
}

package com.edgecam.core.night

import com.edgecam.core.hdr.HdrParams
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object NightParams {
    /** Night pipeline parameters; mirrors `pipeline/params/night.json` plus the per-job values. */
    fun paramsJson(settings: NightSettings, keepRaw: Boolean, gainMapSupported: Boolean): String {
        val s = settings.sanitized()
        return buildJsonObject {
            put("referenceRule", "sharpestAll")
            put("blurRescue", buildJsonObject { put("enabled", s.blurRescue) })
            put("bracket", buildJsonObject { put("enabled", false) })
            put("gainMap", buildJsonObject { put("enabled", gainMapSupported); put("maxBoost", 4.0) })
            put("finish", buildJsonObject {
                put("brightnessRule", "logAverage")
                put("maxAutoGain", 64)
                put("compression", 6)
                put("contrast", 0.25)
                put("sharpenAmount", s.sharpeningPercent / 100.0)
                put("whiteBalance", buildJsonObject { put("mode", "night") })
                put("night", buildJsonObject {
                    put("enabled", true)
                    put("chromaSigma", s.shadowColorSmoothing)
                })
            })
            put("maxFrames", s.maxFrames)
            put("memoryBudgetBytes", HdrParams.MEMORY_BUDGET_BYTES)
            put("produceLinear", keepRaw)
        }.toString()
    }

    fun tuning(settings: NightSettings, base: NightTuning = NightTuning()): NightTuning {
        val s = settings.sanitized()
        return base.copy(
            maxFrames = s.maxFrames,
            handheldBudgetNs = s.handheldBudgetMs * 1_000_000L,
            tripodBudgetNs = s.tripodBudgetMs * 1_000_000L,
        )
    }
}

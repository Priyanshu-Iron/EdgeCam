package com.edgecam.core.hdr

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

object HdrParams {
    const val MEMORY_BUDGET_BYTES = 805_306_368L

    fun paramsJson(settings: HdrSettings, keepRaw: Boolean, gainMapSupported: Boolean): String = buildJsonObject {
        put("maxFrames", settings.baseFrames)
        put("memoryBudgetBytes", MEMORY_BUDGET_BYTES)
        put("produceLinear", keepRaw)
        put("bracket", buildJsonObject { put("enabled", settings.bracket) })
        put("gainMap", buildJsonObject {
            put("enabled", gainMapSupported)
            put("maxBoost", settings.maxBoost)
        })
    }.toString()

    /**
     * Bracketing off (a long frame in the burst is ignored) for the runner's fallback after a "long frame ratio below"
     * refusal: the pipeline still checks the ratio of a present long frame, so minRatio is lowered to just above 1 (its
     * smallest accepted value).
     */
    fun withBracketOff(paramsJson: String): String {
        val o = Json.parseToJsonElement(paramsJson).jsonObject
        val bracket = (o["bracket"] as? JsonObject).orEmpty() +
            mapOf("enabled" to JsonPrimitive(false), "minRatio" to JsonPrimitive(LOWEST_MIN_RATIO))
        return JsonObject(o + ("bracket" to JsonObject(bracket))).toString()
    }

    /** The smallest bracket.minRatio the pipeline accepts is any value above 1. */
    const val LOWEST_MIN_RATIO = 1.000001

    fun withMaxFrames(paramsJson: String, maxFrames: Int): String {
        val o = Json.parseToJsonElement(paramsJson).jsonObject
        return JsonObject(o + ("maxFrames" to JsonPrimitive(maxFrames))).toString()
    }
}

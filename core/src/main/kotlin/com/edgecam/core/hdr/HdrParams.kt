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

    fun withMaxFrames(paramsJson: String, maxFrames: Int): String {
        val o = Json.parseToJsonElement(paramsJson).jsonObject
        return JsonObject(o + ("maxFrames" to JsonPrimitive(maxFrames))).toString()
    }
}

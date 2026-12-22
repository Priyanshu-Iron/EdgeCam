package com.edgecam.core.tuning

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

class TunedParamsError(message: String) : Exception(message)

/** The tuned parameters file (M7 spec 5.2). tools/edgecam_tools/tuned_params.py applies the same rules with the same messages. */
data class TunedParams(val version: Int, val modes: Map<String, JsonObject>) {
    /** [paramsJson] with this file's values for [mode] set; the same text when the file has none. */
    fun overlay(mode: String, paramsJson: String): String {
        val tuned = modes[mode] ?: return paramsJson
        val out = Json.parseToJsonElement(paramsJson).jsonObject.toMutableMap()
        for ((group, values) in tuned) out[group] = JsonObject((out[group] as? JsonObject).orEmpty() + values.jsonObject)
        return JsonObject(out).toString()
    }

    companion object {
        private val COMMON = setOf("merge.temporalStrength", "merge.spatialStrength", "finish.sharpenAmount", "finish.sharpenSigma")
        val ALLOWED: Map<String, Set<String>> = mapOf("hdr" to COMMON, "night" to COMMON + "finish.shadingStrength")
        private val RANGES = mapOf(
            "merge.temporalStrength" to 4.0..16.0, "merge.spatialStrength" to 0.5..2.0, "finish.sharpenAmount" to 0.1..0.45,
            "finish.sharpenSigma" to 0.8..1.4, "finish.shadingStrength" to 0.6..1.0,
        )

        /** Throws [TunedParamsError] when anything in the file is not allowed; a file is used as a whole or not at all. */
        fun parse(text: String): TunedParams {
            val doc = try {
                Json.parseToJsonElement(text)
            } catch (e: SerializationException) {
                throw TunedParamsError("not valid JSON")
            }.obj("tuned params")
            if (doc["schemaVersion"].number()?.intOrNull != 1) throw TunedParamsError("unsupported schemaVersion ${doc["schemaVersion"]}")
            val version = doc["version"].number()?.intOrNull?.takeIf { it >= 0 } ?: throw TunedParamsError("version is not a non-negative integer")
            val modes = doc["modes"].obj("modes")
            for ((mode, params) in modes) {
                val allowed = ALLOWED[mode] ?: throw TunedParamsError("unknown mode $mode")
                for ((group, values) in params.obj(mode)) for ((name, value) in values.obj(group)) check(mode, allowed, "$group.$name", value)
            }
            return TunedParams(version, modes.mapValues { it.value.jsonObject })
        }

        private fun check(mode: String, allowed: Set<String>, key: String, value: JsonElement) {
            val range = RANGES[key] ?: throw TunedParamsError("key $key not tunable")
            if (key !in allowed) throw TunedParamsError("$key not tunable in $mode")
            val v = value.number()?.doubleOrNull?.takeIf { it.isFinite() } ?: throw TunedParamsError("$key is not a finite number")
            if (v !in range) throw TunedParamsError("$key $v outside $range")
        }

        private fun JsonElement?.obj(name: String): JsonObject = this as? JsonObject ?: throw TunedParamsError("$name is not an object")

        private fun JsonElement?.number(): JsonPrimitive? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull && !it.isString }
    }
}

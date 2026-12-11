package com.edgecam.core.night

import java.io.File
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class NightParamsTest {
    private fun parse(s: String) = Json.parseToJsonElement(s).jsonObject

    private fun checkSubset(path: String, expected: JsonElement, actual: JsonElement?) {
        assertNotNull(actual, "missing $path")
        if (expected is JsonObject) expected.forEach { (k, v) -> checkSubset("$path.$k", v, (actual as JsonObject)[k]) }
        else assertEquals(expected, actual, path)
    }

    @Test fun defaults() {
        val o = parse(NightParams.paramsJson(NightSettings(), keepRaw = false, gainMapSupported = true))
        assertEquals(15, o["maxFrames"]!!.jsonPrimitive.int)
        assertEquals(805306368L, o["memoryBudgetBytes"]!!.jsonPrimitive.long)
        assertEquals(false, o["produceLinear"]!!.jsonPrimitive.boolean)
        val file = parse(File("../pipeline/params/night.json").readText())
        file.forEach { (k, v) -> checkSubset(k, v, o[k]) }
    }

    @Test fun switches() {
        val o = parse(NightParams.paramsJson(NightSettings(blurRescue = false), keepRaw = true, gainMapSupported = false))
        assertEquals(false, o["blurRescue"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(false, o["gainMap"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(true, o["produceLinear"]!!.jsonPrimitive.boolean)
    }
}

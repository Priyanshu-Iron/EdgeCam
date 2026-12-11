package com.edgecam.core.hdr

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class HdrSettingsTest {
    private fun dir() = kotlin.io.path.createTempDirectory("hdrs").toFile()

    @Test
    fun missingFileGivesDefaults() = assertEquals(HdrSettings(), HdrSettingsStore(dir()).load())

    @Test
    fun garbageGivesDefaults() {
        val d = dir()
        File(d, "hdr_settings.json").writeText("{not json")
        assertEquals(HdrSettings(), HdrSettingsStore(d).load())
    }

    @Test
    fun clampsFrames() {
        val d = dir()
        val s = HdrSettingsStore(d)
        s.save(HdrSettings(baseFrames = 40, maxBoost = 20.0))
        assertEquals(15, s.load().baseFrames)
        assertEquals(8.0, s.load().maxBoost)
        s.save(HdrSettings(baseFrames = 1, maxBoost = 0.5))
        assertEquals(3, s.load().baseFrames)
        assertEquals(2.0, s.load().maxBoost)
    }

    @Test
    fun roundTrip() {
        val s = HdrSettingsStore(dir())
        val v = HdrSettings(baseFrames = 6, bracket = false, keepRaw = true, keepInputBurst = true, hotPath = HotPath.FOLDER, maxBoost = 3.0)
        s.save(v)
        assertEquals(v, s.load())
    }

    @Test
    fun paramsJson() {
        val o = Json.parseToJsonElement(HdrParams.paramsJson(HdrSettings(), keepRaw = true, gainMapSupported = true)).jsonObject
        assertEquals(8, o["maxFrames"]!!.jsonPrimitive.int)
        assertEquals(805306368L, o["memoryBudgetBytes"]!!.jsonPrimitive.long)
        assertTrue(o["produceLinear"]!!.jsonPrimitive.boolean)
        assertTrue(o["bracket"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(4.0, o["gainMap"]!!.jsonObject["maxBoost"]!!.jsonPrimitive.double)
        val orig = HdrParams.paramsJson(HdrSettings(), true, true)
        val o2 = Json.parseToJsonElement(HdrParams.withMaxFrames(orig, 5)).jsonObject
        assertEquals(5, o2["maxFrames"]!!.jsonPrimitive.int)
        assertEquals(o.filterKeys { it != "maxFrames" }, o2.filterKeys { it != "maxFrames" })
    }
}

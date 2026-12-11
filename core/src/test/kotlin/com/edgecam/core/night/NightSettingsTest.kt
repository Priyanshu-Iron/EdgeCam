package com.edgecam.core.night

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class NightSettingsTest {
    private val dir: File = Files.createTempDirectory("ns").toFile().also { it.deleteOnExit() }
    private val file get() = File(dir, "night_settings.json")

    @Test fun missingAndGarbageGiveDefaults() {
        assertEquals(NightSettings(), NightSettingsStore(dir).load())
        file.writeText("{{ nope")
        assertEquals(NightSettings(), NightSettingsStore(dir).load())
    }

    @Test fun clamps() {
        file.writeText("""{"maxFrames":40}""")
        assertEquals(15, NightSettingsStore(dir).load().maxFrames)
        file.writeText("""{"maxFrames":1,"handheldBudgetMs":10000,"tripodBudgetMs":10}""")
        val s = NightSettingsStore(dir).load()
        assertEquals(3, s.maxFrames); assertEquals(6000, s.handheldBudgetMs); assertEquals(1000, s.tripodBudgetMs)
    }

    @Test fun roundTripAtomic() {
        val s = NightSettings(maxFrames = 9, handheldBudgetMs = 2000, blurRescue = false, keepRaw = true, keepInputBurst = true)
        NightSettingsStore(dir).save(s)
        assertEquals(s, NightSettingsStore(dir).load())
        assertFalse(dir.list()!!.any { it.endsWith(".tmp") })
    }

    @Test fun tuningFromSettings() {
        val t = NightParams.tuning(NightSettings(maxFrames = 9, handheldBudgetMs = 2000))
        assertEquals(9, t.maxFrames)
        assertEquals(2_000_000_000, t.handheldBudgetNs)
        assertEquals(4_000_000_000, t.tripodBudgetNs)
    }
}

package com.edgecam.app

import com.edgecam.core.jobs.JobInput
import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.jobs.JobState
import com.edgecam.core.night.BurstStyle
import com.edgecam.core.night.NightSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.FileNotFoundException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TunedOverlayTest {
    private fun fixture(name: String) = TunedOverlay { File("../tools/tests/data/tuned/$name").readText() }

    private fun job(style: BurstStyle, night: NightSettings = NightSettings()) = JobRecord(
        jobId = "a", createdAtMs = 1, state = JobState.QUEUED, cameraId = "0", input = JobInput("memory"), hotPath = "memory",
        mode = style.jobMode, paramsJson = style.params(night, gainMap = true), rotationDegrees = 90, keepRaw = false,
        keepInputBurst = false, calibrationDir = null, warnings = listOf("earlier"),
    )

    private fun JobRecord.param(group: String, key: String) =
        Json.parseToJsonElement(paramsJson).jsonObject[group]?.jsonObject?.get(key)?.jsonPrimitive?.double

    @Test fun nightGetsTheTunedValues() {
        val out = fixture("valid_v1.json").apply(job(BurstStyle.NIGHT), NightSettings())
        assertEquals(1, out.tunedParamsVersion)
        assertEquals(16.0, out.param("merge", "temporalStrength"))
        assertEquals(0.3, out.param("finish", "sharpenAmount"))
        assertEquals(6.0, out.param("finish", "compression"))
        assertEquals(listOf("earlier"), out.warnings)
    }

    @Test fun modesOutsideTheFileKeepTheirParameters() {
        val before = job(BurstStyle.ASTRO)
        assertEquals(before.copy(tunedParamsVersion = 1), fixture("valid_v1.json").apply(before, NightSettings()))
    }

    @Test fun aRefusedFileChangesNothingAndWarns() {
        val before = job(BurstStyle.NIGHT)
        val overlay = fixture("bad_key.json")
        val out = overlay.apply(before, NightSettings())
        assertEquals(before.paramsJson, out.paramsJson)
        assertNull(out.tunedParamsVersion)
        assertEquals(listOf("earlier", "tuned params refused: key finish.compression not tunable"), out.warnings)
        assertEquals("Untuned: key finish.compression not tunable", overlay.label)
    }

    @Test fun aMissingFileWarns() {
        val out = TunedOverlay { throw FileNotFoundException("tuned_params.json") }.apply(job(BurstStyle.NIGHT), NightSettings())
        assertEquals("tuned params refused: cannot read tuned_params.json", out.warnings.last())
    }

    /** The user's own sharpening wins, and the photo no longer counts as taken with the tuned version. */
    @Test fun handSetNightSharpeningIsKept() {
        val night = NightSettings(sharpeningPercent = 50)
        val out = fixture("valid_v1.json").apply(job(BurstStyle.NIGHT, night), night)
        assertEquals(0.5, out.param("finish", "sharpenAmount"))
        assertEquals(16.0, out.param("merge", "temporalStrength"))
        assertNull(out.tunedParamsVersion)
        assertEquals("tuned params v1 used, but with your Night sharpening", out.warnings.last())
    }

    @Test fun theShippedFileLoads() {
        val overlay = TunedOverlay { File("../pipeline/params/tuned/tuned_params.json").readText() }
        assertEquals(true, overlay.label.startsWith("Tuned params v"))
    }
}

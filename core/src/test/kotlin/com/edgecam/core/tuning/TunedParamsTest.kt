package com.edgecam.core.tuning

import kotlinx.serialization.json.Json
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The fixtures and messages are shared with tools/tests/test_tuned_params.py. */
class TunedParamsTest {
    private val data = File("../tools/tests/data/tuned")
    private val v1 = TunedParams.parse(File(data, "valid_v1.json").readText())
    private val nightJson = File("../pipeline/params/night.json").readText()

    @Test fun refusesWhatPythonRefuses() {
        val cases = File(data, "refused.txt").readLines().map { it.split("\t") }
        assertEquals(9, cases.size)
        for ((file, message) in cases) {
            assertEquals(message, assertFailsWith<TunedParamsError>(file) { TunedParams.parse(File(data, file).readText()) }.message)
        }
    }

    @Test fun overlaysLikePython() {
        assertEquals(1, v1.version)
        assertEquals(Json.parseToJsonElement(File(data, "valid_v1_night_overlaid.json").readText()),
            Json.parseToJsonElement(v1.overlay("night", nightJson)))
    }

    @Test fun leavesUntunedModesAsTheyAre() {
        assertEquals("{ }", v1.overlay("superRes2x", "{ }"))
        val shipped = TunedParams.parse(File("../pipeline/params/tuned/tuned_params.json").readText())
        if (shipped.version == 0) assertEquals("{}", shipped.overlay("hdr", "{}"))
    }

    @Test fun createsGroupsTheModeDoesNotSet() {
        assertEquals(
            Json.parseToJsonElement("""{"maxFrames":8,"merge":{"temporalStrength":4.0,"spatialStrength":2.0},"finish":{"sharpenAmount":0.45,"sharpenSigma":0.8}}"""),
            Json.parseToJsonElement(v1.overlay("hdr", """{"maxFrames":8}""")),
        )
    }
}

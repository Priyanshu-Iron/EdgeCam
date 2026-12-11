package com.edgecam.core.hdr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class LongFrameRatioTest {
    private fun json(s: String) = Json.parseToJsonElement(s).jsonObject

    private fun manifest(vararg frames: String) = json("""{"cameraId":"0","frames":[${frames.joinToString(",")}]}""")

    private fun f(e: Long, iso: Int, role: String = "base", extra: String = "") =
        """{"exposureTimeNs":$e,"iso":$iso,"bracketRole":"$role"$extra}"""

    @Test
    fun ratioAndThreshold_matchThePipeline() {
        assertEquals(2.0, LongFrameRatio.ratio(20_000_000, 100, 10_000_000, 100))
        assertEquals(2.0, LongFrameRatio.ratio(10_000_000, 200, 10_000_000, 100), "exposure x ISO")
        assertTrue(LongFrameRatio.ratio(0, 100, 10_000_000, 100).isNaN())
        assertFalse(LongFrameRatio.tooLow(1.5), "exactly minRatio passes")
        assertTrue(LongFrameRatio.tooLow(1.4999))
        assertTrue(LongFrameRatio.tooLow(Double.NaN))
        assertNull(LongFrameRatio.check(ExposurePart(20_000_000, 100), 10_000_000, 100))
        assertEquals(
            "long frame dropped: exposure ratio 1.20 below 1.50",
            LongFrameRatio.check(ExposurePart(12_000_000, 100), 10_000_000, 100),
        )
        assertEquals(1.5, HdrTuning().keepLongRatio, "camera and pipeline agree on the minimum")
    }

    @Test
    fun manifestRatio_usesTheLargestBaseProduct_andSkipsDroppedOrIncompleteFrames() {
        val m = manifest(f(10_000_000, 100), f(30_000_000, 100, "long"), f(10_100_000, 100))
        val (i, r) = LongFrameRatio.manifestRatio(m)!!
        assertEquals(1, i)
        assertEquals(30_000_000.0 / 10_100_000.0, r, 1e-12)
        assertNull(LongFrameRatio.manifestRatio(manifest(f(10_000_000, 100), f(10_000_000, 100))), "no long frame")
        assertNull(
            LongFrameRatio.manifestRatio(manifest(f(10_000_000, 100), f(30_000_000, 100, "long", ""","dropped":true"""))),
            "a dropped long frame is not used",
        )
        val ignoredBase = manifest(f(10_000_000, 100), f(12_000_000, 100, "long"), f(90_000_000, 100, "base", ""","complete":false"""))
        assertEquals(1.2, LongFrameRatio.manifestRatio(ignoredBase)!!.second, 1e-12)
    }

    @Test
    fun withoutFrame_andWithFrameDropped() {
        val m = manifest(f(1, 1), f(2, 1, "long"), f(3, 1))
        val without = LongFrameRatio.withoutFrame(m, 1)["frames"]!!.jsonArray
        assertEquals(listOf("1", "3"), without.map { it.jsonObject["exposureTimeNs"]!!.jsonPrimitive.content })
        val dropped = LongFrameRatio.withFrameDropped(m, 1)
        assertEquals("0", dropped["cameraId"]!!.jsonPrimitive.content)
        assertEquals(
            listOf(null, "true", null),
            dropped["frames"]!!.jsonArray.map { (it as JsonObject)["dropped"]?.jsonPrimitive?.content },
        )
    }

    @Test
    fun minRatioOfParams() {
        assertEquals(1.5, LongFrameRatio.minRatioOf(json("""{"maxFrames":8}""")))
        assertEquals(2.0, LongFrameRatio.minRatioOf(json("""{"bracket":{"enabled":true,"minRatio":2}}""")))
    }

    @Test
    fun withBracketOff_keepsTheOtherParams() {
        val p = json(HdrParams.withBracketOff(HdrParams.paramsJson(HdrSettings(), keepRaw = true, gainMapSupported = true)))
        val bracket = p["bracket"]!!.jsonObject
        assertEquals("false", bracket["enabled"]!!.jsonPrimitive.content)
        assertEquals(HdrParams.LOWEST_MIN_RATIO, bracket["minRatio"]!!.jsonPrimitive.content.toDouble())
        assertTrue(HdrParams.LOWEST_MIN_RATIO > 1.0)
        assertEquals("true", p["produceLinear"]!!.jsonPrimitive.content)
        assertTrue("gainMap" in p)
    }
}

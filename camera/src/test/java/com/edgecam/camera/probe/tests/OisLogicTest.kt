package com.edgecam.camera.probe.tests

import com.edgecam.core.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class OisLogicTest {
    @Test
    fun focalLengthPx_isFocalLengthOverPixelPitch() {
        // 5 mm lens, 6.4 mm wide sensor, 4000 pixels across: pitch 0.0016 mm, 3125 px.
        assertEquals(3125.0, focalLengthPx(5.0, 6.4, 4000), 1e-6)
    }

    @Test
    fun focalLengthPx_rejectsNonPositiveInputs() {
        assertFailsWith<IllegalArgumentException> { focalLengthPx(0.0, 6.4, 4000) }
        assertFailsWith<IllegalArgumentException> { focalLengthPx(5.0, 0.0, 4000) }
        assertFailsWith<IllegalArgumentException> { focalLengthPx(5.0, 6.4, 0) }
        assertFailsWith<IllegalArgumentException> { focalLengthPx(Double.NaN, 6.4, 4000) }
    }

    @Test
    fun exposure_isAtMostOneTwoHundredFiftiethAndWithinRange() {
        assertEquals(4_000_000L, oisExposureNs(10_000, 1_000_000_000))
        assertEquals(2_000_000L, oisExposureNs(10_000, 2_000_000))
        assertEquals(5_000_000L, oisExposureNs(5_000_000, 6_000_000)) // range starts above 1/250 s: the shortest allowed
    }

    @Test
    fun iso_scalesTowardTargetAndClamps() {
        assertEquals(200, isoForTarget(100, signal = 50.0, targetSignal = 100.0, lower = 50, upper = 6400))
        assertEquals(6400, isoForTarget(100, 0.001, 100.0, 50, 6400))
        assertEquals(50, isoForTarget(100, 10_000.0, 100.0, 50, 6400))
        assertEquals(6400, isoForTarget(100, 0.0, 100.0, 50, 6400)) // no signal: as sensitive as allowed
    }

    @Test
    fun result_carriesBothFolderListsAndFocalLength() {
        val r = oisResult(listOf("d1", "d2", "d3"), listOf("o1", "o2", "o3"), 3125.0)
        assertEquals(Verdict.INCONCLUSIVE, r.verdict)
        assertEquals("awaiting PC analysis", r.reason)
        assertEquals(listOf("d1", "d2", "d3"), r.evidence["default"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("o1", "o2", "o3"), r.evidence["oisOnRequested"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(3125.0, r.evidence["focalLengthPx"]!!.jsonPrimitive.content.toDouble())
        assertTrue(setOf("default", "oisOnRequested", "focalLengthPx").all { it in r.evidence })
    }

    @Test
    fun result_withoutError_hasNoErrorKey() {
        assertFalse("oisOnRequestedError" in oisResult(listOf("d1"), listOf("o1"), 3125.0).evidence)
    }

    @Test
    fun result_withOisOnRequestedError_keepsDefaultBurstsAndRecordsTheError() {
        val r = oisResult(listOf("d1", "d2", "d3"), emptyList(), 3125.0, com.edgecam.camera.CameraFailure(5, "request failed"))
        assertEquals(Verdict.INCONCLUSIVE, r.verdict)
        assertEquals("awaiting PC analysis", r.reason)
        assertEquals(listOf("d1", "d2", "d3"), r.evidence["default"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(0, r.evidence["oisOnRequested"]!!.jsonArray.size)
        val error = r.evidence["oisOnRequestedError"]!!.jsonObject
        assertEquals(5, error["code"]!!.jsonPrimitive.content.toInt())
        assertEquals("request failed", error["message"]!!.jsonPrimitive.content)
        val other = oisResult(listOf("d1"), emptyList(), 3125.0, IllegalArgumentException("bad key")).evidence["oisOnRequestedError"]!!.jsonObject
        assertEquals(JsonNull, other["code"])
        assertEquals("IllegalArgumentException: bad key", other["message"]!!.jsonPrimitive.content)
    }

    @Test
    fun burstsCatching_keepsBurstsBeforeAFailureAndTheFailure() {
        val (folders, error) = burstsCatching(3) { i -> if (i == 2) throw com.edgecam.camera.CameraFailure(1, "x") else "o$i" }
        assertEquals(listOf("o0", "o1"), folders)
        assertEquals("x", error!!.message)
        val (all, none) = burstsCatching(3) { i -> "o$i" }
        assertEquals(listOf("o0", "o1", "o2"), all)
        assertNull(none)
        assertFailsWith<kotlin.coroutines.cancellation.CancellationException> {
            burstsCatching(3) { throw kotlin.coroutines.cancellation.CancellationException("c") }
        }
    }
}

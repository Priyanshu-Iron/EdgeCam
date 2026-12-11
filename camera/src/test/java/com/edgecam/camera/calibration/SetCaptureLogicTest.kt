package com.edgecam.camera.calibration

import com.edgecam.camera.probe.tests.TagRecorder
import com.edgecam.core.Verdict
import com.edgecam.core.calibration.CalibrationSetRecord
import com.edgecam.core.calibration.ExposureRoute
import com.edgecam.core.calibration.PlannedSet
import com.edgecam.core.calibration.SetKind
import com.edgecam.core.calibration.SetStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

class SetCaptureLogicTest {
    private val standardMaxNs = 249_986_056L
    private val longNs = 1_999_888_448L

    private fun ladder(ns: Long, hotPixelMode: Int = 0) =
        PlannedSet(SetKind.LADDER, 1600, ns, ExposureRoute.STANDARD, 6, hotPixelMode = hotPixelMode)

    @Test
    fun routeESettings_limitRequestsInFlightToFour_andUseTheVendorRoute() {
        val s = setCaptureSettings("0", 32, ladder(longNs), longNs, standardMaxNs, TagRecorder())
        assertEquals(4, s.maxRequestsInFlight)
        assertFalse(s.standardExposureControls)
        assertEquals(mapOf("route" to "E", "configuration" to "E", "setKind" to "ladder"), s.extraTagsForManifest)
        assertTrue(s.persist)
        assertFalse(s.withPreview)
    }

    @Test
    fun standardSettings_keepTheDefaultInFlight() {
        val s = setCaptureSettings("0", 32, ladder(100_000_000L), 100_000_000L, standardMaxNs, TagRecorder())
        assertNull(s.maxRequestsInFlight)
        assertTrue(s.standardExposureControls)
        assertEquals(100_000_000L, s.exposureTimeNs)
        assertEquals(100_000_000L, s.frameDurationNs)
        assertEquals(1600, s.iso)
        assertEquals(6, s.frameCount)
        assertEquals(mapOf("route" to "standard", "configuration" to "none", "setKind" to "ladder"), s.extraTagsForManifest)
    }

    @Test
    fun hotPixelModeComesFromTheSet() {
        val set = PlannedSet(SetKind.DARK_HQ, 1600, longNs, ExposureRoute.VENDOR_E, 6, hotPixelMode = 2)
        val s = setCaptureSettings("0", 32, set, longNs, standardMaxNs, TagRecorder())
        assertEquals(2, s.hotPixelMode)
        assertEquals("darkHq", s.extraTagsForManifest["setKind"])
    }

    @Test
    fun longExposureFacts_fromEvidence_orNotProbed() {
        val e = JsonObject(mapOf("maxWorkingExposureNs" to JsonPrimitive(longNs), "bestConfiguration" to JsonPrimitive("E")))
        assertEquals(LongExposureFacts(longNs, vendorRouteE = true, probed = true), longExposureFacts(e, standardMaxNs))
        val a = JsonObject(mapOf("maxWorkingExposureNs" to JsonPrimitive(standardMaxNs), "bestConfiguration" to JsonPrimitive("A")))
        assertEquals(LongExposureFacts(standardMaxNs, vendorRouteE = false, probed = true), longExposureFacts(a, standardMaxNs))
        assertEquals(LongExposureFacts(standardMaxNs, vendorRouteE = false, probed = false), longExposureFacts(null, standardMaxNs))
        assertEquals(LongExposureFacts(standardMaxNs, vendorRouteE = false, probed = false), longExposureFacts(JsonObject(emptyMap()), standardMaxNs))
    }

    @Test
    fun isoOverride_restrictsPlannedIsos_butKeepsTheHqSet() {
        val sets = listOf(
            PlannedSet(SetKind.LADDER, 1600, 1L, ExposureRoute.STANDARD, 6),
            PlannedSet(SetKind.LADDER, 6400, 1L, ExposureRoute.STANDARD, 6),
            PlannedSet(SetKind.DARK_HQ, 1600, 1L, ExposureRoute.STANDARD, 6, hotPixelMode = 2),
        )
        assertEquals(sets, restrictIsos(sets, null))
        assertEquals(listOf(sets[0], sets[2]), restrictIsos(sets, listOf(1600)))
        assertEquals(listOf(sets[2]), restrictIsos(sets, listOf(100)))
    }

    private fun record(status: SetStatus, iso: Int = 100) = CalibrationSetRecord(
        kind = SetKind.DARK, iso = iso, exposureNs = 10_000_000L, route = ExposureRoute.STANDARD, folder = "f",
        framesRequested = 4, framesSaved = 4, status = status,
    )

    @Test
    fun stepVerdict_worksOnlyWhenEverySetIsOkOrPartial() {
        assertEquals(Verdict.WORKS to null, stepVerdict(listOf(record(SetStatus.OK), record(SetStatus.PARTIAL))))
        val (v, reason) = stepVerdict(listOf(record(SetStatus.OK), record(SetStatus.FAILED, 200), record(SetStatus.OUT_OF_RANGE, 400)))
        assertEquals(Verdict.INCONCLUSIVE, v)
        assertEquals("set statuses: dark ISO 100 10 ms ok; dark ISO 200 10 ms failed; dark ISO 400 10 ms outOfRange", reason)
        assertEquals(Verdict.INCONCLUSIVE to "no sets planned", stepVerdict(emptyList()))
    }

    @Test
    fun timeout_isFramesTimesFrameTimePlus3s_plus120s_atLeast10Minutes() {
        assertEquals(600_000L, stepTimeoutMs(listOf(10_000_000L to 4)))
        // 30 frames of 2 s at configuration E (frame time 2 x 2 s + 1 s = 5 s): 30 x 8 s + 120 s is under the floor.
        assertEquals(600_000L, stepTimeoutMs(listOf(5_000_000_000L to 30)))
        assertEquals(100 * 8_000L + 4 * 3_010L + 120_000L, stepTimeoutMs(listOf(5_000_000_000L to 100, 10_000_000L to 4)))
    }

    @Test
    fun frameTime_isLongerUnderRouteE() {
        assertEquals(100_000_000L, setFrameTimeNs(100_000_000L, standardMaxNs))
        assertEquals(2 * longNs + 1_000_000_000L, setFrameTimeNs(longNs, standardMaxNs))
    }

    @Test
    fun evidence_carriesSetsAndPlanFacts() {
        val facts = LongExposureFacts(longNs, vendorRouteE = true, probed = true)
        val e = stepEvidence(listOf(record(SetStatus.OK)), 100, 25600, standardMaxNs, facts)
        assertEquals(1, e["sets"]!!.jsonArray.size)
        assertEquals(listOf(100L, 25600L), e["isoRange"]!!.jsonArray.map { it.jsonPrimitive.longOrNull })
        assertEquals(standardMaxNs, e["standardMaxNs"]!!.jsonPrimitive.longOrNull)
        assertEquals(longNs, e["longestWorkingNs"]!!.jsonPrimitive.longOrNull)
        assertEquals("true", e["vendorRouteE"]!!.jsonPrimitive.content)
        assertFalse("longExposure" in e)
        val none = stepEvidence(emptyList(), 100, 25600, standardMaxNs, LongExposureFacts(standardMaxNs, false, probed = false))
        assertEquals("not probed", none["longExposure"]!!.jsonPrimitive.content)
    }

    @Test
    fun meteredFraction_isSignalOverRange() {
        assertEquals(0.5, fractionOfRange(signalDn = 479.5, blackDn = 64.0, whiteLevel = 1023), 1e-12)
    }
}

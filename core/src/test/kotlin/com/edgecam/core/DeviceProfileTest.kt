package com.edgecam.core

import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeviceProfileTest {
    private fun profile(fingerprint: String = "fp") = DeviceProfile(
        generatedAt = "2026-10-06T00:00:00Z", appVersion = "0.1", model = "m", buildFingerprint = fingerprint, apiLevel = 37,
        cameras = mapOf(
            "0" to CameraProfile(
                advertised = JsonObject(emptyMap()),
                tests = mapOf(
                    ProbeTestNames.OIS to TestResult(Verdict.INCONCLUSIVE, reason = "no data"),
                    ProbeTestNames.BURST_RATE to TestResult(Verdict.WORKS),
                ),
            ),
        ),
    )

    @Test
    fun verdictsSerialiseAsSpecStrings() {
        val tests = mapOf(
            "a" to TestResult(Verdict.WORKS),
            "b" to TestResult(Verdict.DOES_NOT_WORK),
            "c" to TestResult(Verdict.INCONCLUSIVE),
        )
        val p = profile().copy(cameras = mapOf("0" to CameraProfile(JsonObject(emptyMap()), tests)))
        val text = DeviceProfileJson.encode(p)
        assertTrue("\"works\"" in text)
        assertTrue("\"does_not_work\"" in text)
        assertTrue("\"inconclusive\"" in text)
        assertEquals(p, DeviceProfileJson.decode(text))
    }

    @Test
    fun merge_replacesTestAndMarksPcSource() {
        val overrides = ProfileOverrides("fp", mapOf("0" to mapOf(ProbeTestNames.OIS to TestResult(Verdict.WORKS, VerdictSource.PHONE))))
        val merged = DeviceProfileJson.merge(profile(), overrides)
        val tests = merged.cameras["0"]!!.tests
        assertEquals(Verdict.WORKS, tests[ProbeTestNames.OIS]!!.verdict)
        assertEquals(VerdictSource.PC, tests[ProbeTestNames.OIS]!!.source)
        assertEquals(profile().cameras["0"]!!.tests[ProbeTestNames.BURST_RATE], tests[ProbeTestNames.BURST_RATE])
    }

    @Test
    fun merge_ignoresStaleFingerprint() {
        val p = profile("new")
        val overrides = ProfileOverrides("old", mapOf("0" to mapOf(ProbeTestNames.OIS to TestResult(Verdict.WORKS))))
        assertEquals(p, DeviceProfileJson.merge(p, overrides))
    }

    @Test
    fun needsReprobe_onFingerprintChange() {
        assertTrue(DeviceProfileJson.needsReprobe(profile("a"), "b"))
        assertFalse(DeviceProfileJson.needsReprobe(profile("a"), "a"))
    }
}

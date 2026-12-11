package com.edgecam.camera.probe.tests

import com.edgecam.core.Verdict
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class FullResRawLogicTest {
    private val full = PixelSize(8192, 6144)
    private val binned = PixelSize(4096, 3072)

    @Test
    fun flatList_isReadAsWidthHeightPairs() {
        assertEquals(listOf(PixelSize(8192, 6144), PixelSize(4096, 3072)), sizesFromFlatList(listOf(8192, 6144, 4096, 3072)))
    }

    @Test
    fun flatList_dropsTrailingOddValueAndNonPositivePairs() {
        assertEquals(listOf(PixelSize(10, 20)), sizesFromFlatList(listOf(10, 20, 0, 5, -1, 7, 99)))
    }

    @Test
    fun candidate_isLargestListedSizeAboveTheLargestAdvertised() {
        val listed = listOf(PixelSize(4096, 768), binned, full, PixelSize(4096, 2304))
        assertEquals(full, fullResCandidate(listed, binned))
    }

    @Test
    fun candidate_isNullWhenNothingIsLargerThanAdvertised() {
        assertNull(fullResCandidate(listOf(binned, PixelSize(4096, 2304)), binned))
        assertNull(fullResCandidate(emptyList(), binned))
    }

    @Test
    fun candidate_equalAreaIsNotLarger() {
        assertNull(fullResCandidate(listOf(PixelSize(3072, 4096)), binned))
    }

    @Test
    fun candidate_withNoAdvertisedSize_isLargestListed() {
        assertEquals(full, fullResCandidate(listOf(binned, full), null))
    }

    @Test
    fun attemptNames_standardMaxResOnlyWhenMapListsRaw() {
        assertEquals(listOf("standardMaxRes", "plainRaw16", "plainRaw10", "motRaw16"), attemptNames(maxResMapListsRaw = true))
        assertEquals(listOf("plainRaw16", "plainRaw10", "motRaw16"), attemptNames(maxResMapListsRaw = false))
    }

    @Test
    fun attempts_stopAtFirstSuccess() = runBlocking<Unit> {
        val tried = mutableListOf<String>()
        val log = runAttempts(listOf("a", "b", "c")) { name ->
            tried += name
            if (name == "b") AttemptOutcome(true, null, null) else AttemptOutcome(false, 3, "no frame")
        }
        assertEquals(listOf("a", "b"), tried)
        assertEquals("b", log.workingAttempt)
        assertEquals(listOf(false, true), log.records.map { it.works })
        assertEquals(3, log.records[0].errorCode)
    }

    @Test
    fun attempts_allFail_recordsEachWithAReason() = runBlocking<Unit> {
        val log = runAttempts(listOf("a", "b")) { AttemptOutcome(false, null, null) }
        assertNull(log.workingAttempt)
        assertEquals(2, log.records.size)
        assertTrue(log.records.all { !it.reason.isNullOrBlank() })
    }

    @Test
    fun result_noCandidate_isDoesNotWorkWithEmptyAttempts() {
        val r = fullResResult(null, AttemptLog(emptyList()), null, null)
        assertEquals(Verdict.DOES_NOT_WORK, r.verdict)
        assertEquals("no larger RAW size listed", r.reason)
        assertEquals(0, r.evidence["attempts"]!!.jsonArray.size)
        assertEquals(JsonNull, r.evidence["candidateSize"])
        assertEquals(JsonNull, r.evidence["workingAttempt"])
    }

    @Test
    fun result_allAttemptsFail_isDoesNotWork() = runBlocking<Unit> {
        val log = runAttempts(listOf("plainRaw16")) { AttemptOutcome(false, 7, "configure failed") }
        val r = fullResResult(full, log, null, null)
        assertEquals(Verdict.DOES_NOT_WORK, r.verdict)
        assertEquals("8192x6144", r.evidence["candidateSize"]!!.jsonPrimitive.content)
        val attempt = r.evidence["attempts"]!!.jsonArray.single().jsonObject
        assertEquals("plainRaw16", attempt["name"]!!.jsonPrimitive.content)
        assertEquals("does_not_work", attempt["verdict"]!!.jsonPrimitive.content)
        assertEquals(7, attempt["errorCode"]!!.jsonPrimitive.content.toInt())
        assertEquals("configure failed", attempt["reason"]!!.jsonPrimitive.content)
    }

    @Test
    fun result_working_isWorksWithBothBursts() = runBlocking<Unit> {
        val log = runAttempts(listOf("plainRaw16")) { AttemptOutcome(true, null, null) }
        val r = fullResResult(full, log, BurstFolders("20260101_full", "20260101_binned"), null)
        assertEquals(Verdict.WORKS, r.verdict)
        assertEquals("plainRaw16", r.evidence["workingAttempt"]!!.jsonPrimitive.content)
        assertEquals("20260101_full", r.evidence["fullResBurst"]!!.jsonPrimitive.content)
        assertEquals("20260101_binned", r.evidence["binnedBurst"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, r.evidence["attempts"]!!.jsonArray.single().jsonObject["reason"])
    }

    @Test
    fun result_workingButCaptureFailed_isInconclusiveWithTheFailure() = runBlocking<Unit> {
        val log = runAttempts(listOf("plainRaw16")) { AttemptOutcome(true, null, null) }
        val r = fullResResult(full, log, null, "timed out")
        assertEquals(Verdict.INCONCLUSIVE, r.verdict)
        assertTrue(r.reason!!.contains("timed out"))
        assertEquals(JsonNull, r.evidence["fullResBurst"])
    }

    @Test
    fun detail_isInconclusiveAwaitingPcAnalysis() {
        val r = fullResDetailResult(BurstFolders("f", "b"))
        assertEquals(Verdict.INCONCLUSIVE, r.verdict)
        assertEquals("awaiting PC analysis", r.reason)
        assertEquals(JsonPrimitive("f"), r.evidence["fullResBurst"])
        assertEquals(JsonPrimitive("b"), r.evidence["binnedBurst"])
        assertEquals(setOf("fullResBurst", "binnedBurst"), r.evidence.keys)
        assertNotNull(r)
    }

    @Test
    fun attemptCatching_recordsCameraFailureWithItsCode() {
        val outcome = attemptCatching { throw com.edgecam.camera.CameraFailure(4, "device error") }
        assertEquals(AttemptOutcome(false, 4, "device error"), outcome)
    }

    @Test
    fun attemptCatching_recordsIllegalStateAsAFailedAttempt() {
        val outcome = attemptCatching { checkNotNull(null) { "no ISO range" } }
        assertEquals(AttemptOutcome(false, null, "IllegalStateException: no ISO range"), outcome)
    }

    @Test
    fun attemptCatching_passesCancellationThrough() {
        assertFailsWith<kotlin.coroutines.cancellation.CancellationException> {
            attemptCatching { throw kotlin.coroutines.cancellation.CancellationException("cancelled") }
        }
    }

    @Test
    fun failureCatching_givesValueOrDescription() {
        assertEquals("ok" to null, failureCatching { "ok" })
        assertEquals(null to "burst not saved", failureCatching<String> { throw com.edgecam.camera.CameraFailure(null, "burst not saved") })
        assertEquals(null to "IllegalStateException: no exposure range", failureCatching<String> { error("no exposure range") })
        assertFailsWith<kotlin.coroutines.cancellation.CancellationException> {
            failureCatching<String> { throw kotlin.coroutines.cancellation.CancellationException("cancelled") }
        }
    }
}

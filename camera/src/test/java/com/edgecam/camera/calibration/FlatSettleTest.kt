package com.edgecam.camera.calibration

import com.edgecam.camera.CameraFailure
import com.edgecam.core.InsufficientSpaceException
import com.edgecam.core.calibration.CalibrationSetRecord
import com.edgecam.core.calibration.ExposureRoute
import com.edgecam.core.calibration.SetKind
import com.edgecam.core.calibration.SetStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** M2: the first flat set's folder is deleted only once the recapture is saved and usable. M3: no prediction as measurement. */
class FlatSettleTest {
    private val level = 0.40
    private val first = CalibrationSetRecord(
        SetKind.FLAT, 100, 10_000_000, ExposureRoute.STANDARD, targetFraction = level, measuredFraction = 0.90,
        folder = "first", framesRequested = 4, framesSaved = 4, status = SetStatus.OK,
    )

    private fun second(measured: Double?, status: SetStatus = SetStatus.OK) =
        first.copy(exposureNs = 4_444_444, measuredFraction = measured, folder = "second", status = status, framesSaved = if (status == SetStatus.FAILED) 1 else 4)

    private fun settle(deleted: MutableList<String>, recapture: suspend (Long, Double) -> CalibrationSetRecord) = runBlocking {
        settleFlat(first, level, 1_000, 2_000_000_000, recapture) { deleted += it }
    }

    @Test
    fun usableRecaptureReplacesAndOnlyThenDeletesTheFirst() {
        val deleted = mutableListOf<String>()
        val r = settle(deleted) { ns, _ -> assertEquals(emptyList(), deleted); second(0.41).copy(exposureNs = ns) }
        assertEquals("second", r.folder)
        assertEquals(SetStatus.OK, r.status)
        assertEquals(listOf("first"), deleted)
    }

    @Test
    fun usableButStillOutOfRangeRecaptureIsOutOfRange() {
        val deleted = mutableListOf<String>()
        val r = settle(deleted) { _, _ -> second(0.80) }
        assertEquals("second", r.folder)
        assertEquals(SetStatus.OUT_OF_RANGE, r.status)
        assertEquals(listOf("first"), deleted)
    }

    @Test
    fun failedRecaptureKeepsTheFirstAsOutOfRange() {
        val deleted = mutableListOf<String>()
        val r = settle(deleted) { _, _ -> second(null, SetStatus.FAILED) }
        assertEquals("first", r.folder)
        assertEquals(SetStatus.OUT_OF_RANGE, r.status)
        assertEquals(0.90, r.measuredFraction)
        assertTrue(r.reason!!.startsWith("centre level 0.900, target 0.40"), r.reason)
        assertEquals(listOf("second"), deleted)
    }

    @Test
    fun recaptureThatThrowsKeepsTheFirst() {
        for (e in listOf(InsufficientSpaceException(10, 1), CameraFailure(4, "camera device error"))) {
            val deleted = mutableListOf<String>()
            val r = settle(deleted) { _, _ -> throw e }
            assertEquals("first", r.folder)
            assertEquals(SetStatus.OUT_OF_RANGE, r.status)
            assertTrue("recapture failed" in r.reason!!, r.reason)
            assertEquals(emptyList(), deleted)
        }
    }

    @Test
    fun withinToleranceIsKept() {
        val deleted = mutableListOf<String>()
        val ok = first.copy(measuredFraction = 0.42)
        val r = runBlocking { settleFlat(ok, level, 1_000, 2_000_000_000, { _, _ -> error("no recapture") }) { deleted += it } }
        assertEquals(ok, r)
    }

    @Test
    fun measuredIsTheFirstSavedFrameWithAResult() {
        val m = FirstSavedFrameLevel()
        m.offer(hasResult = false) { error("frame without a result is not metered") }
        m.offer(hasResult = true) { 0.33 }
        m.offer(hasResult = true) { 0.99 }
        assertEquals(0.33, m.fraction)
    }

    @Test
    fun noCaptureResultRecordsNoMeasurementNotThePrediction() {
        assertEquals(null to REASON_NOT_METERED, measuredFor(meterFirstFrame = true, metered = null, given = 0.40))
        assertEquals(0.37 to null, measuredFor(meterFirstFrame = true, metered = 0.37, given = 0.40))
        assertEquals(0.40 to null, measuredFor(meterFirstFrame = false, metered = null, given = 0.40))
        assertNull(FirstSavedFrameLevel().fraction)
    }
}

package com.edgecam.core.calibration

import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CalibrationRunStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val t0 = LocalDateTime.of(2026, 12, 11, 10, 0, 0)
    private val r = TestResult(Verdict.WORKS)

    private fun create(root: java.io.File, at: LocalDateTime = t0, camera: String = "0") =
        CalibrationRunStore.create(root, at, camera, "1.0", "moto", "fp")

    @Test fun sameSecondGetsSuffix() {
        val root = tmp.newFolder()
        val a = create(root)
        val b = create(root)
        assertEquals("2026-12-11_10-00-00", a.runDir.name)
        assertEquals("2026-12-11_10-00-00_2", b.runDir.name)
        assertEquals("0", a.manifest().cameraId)
        assertEquals(java.io.File(a.runDir, "bursts"), a.burstsDir)
    }

    @Test fun saveAndReopen() {
        val s = create(tmp.newFolder())
        s.requireCamera("0")
        s.saveTest("0", "darkNoise", r)
        assertEquals(setOf("darkNoise"), CalibrationRunStore.open(s.runDir).savedTests("0"))
        assertThrows(IllegalStateException::class.java) { s.saveTest("2", "darkNoise", r) }
        assertThrows(IllegalStateException::class.java) { s.requireCamera("2") }
    }

    @Test fun recordsRoundTrip() {
        val recs = listOf(
            CalibrationSetRecord(SetKind.LADDER, 1600, 1_000_000_000, ExposureRoute.VENDOR_E, folder = "f", framesRequested = 6, framesSaved = 6, status = SetStatus.OK),
            CalibrationSetRecord(SetKind.FLAT, 100, 5_000_000, ExposureRoute.STANDARD, 0.4, 0.9, 0, null, 4, 0, SetStatus.OUT_OF_RANGE, "too bright"),
        )
        val ev = CalibrationRunJson.setsEvidence(recs)
        assertEquals(recs, CalibrationRunJson.sets(TestResult(Verdict.WORKS, evidence = ev)))
        val text = ev.toString()
        assertTrue(text.contains("\"outOfRange\""))
        assertTrue(text.contains("\"E\""))
    }

    @Test fun manifestRoundTrip() {
        val s = create(tmp.newFolder())
        val m = s.manifest()
        assertEquals(m, CalibrationRunJson.decode(CalibrationRunJson.encode(m)))
    }

    @Test fun latestUnfinished() {
        val root = tmp.newFolder()
        val flows = setOf("darkNoise", "flatField")
        val older = create(root, t0)
        val newer = create(root, t0.plusMinutes(5))
        val other = create(root, t0.plusMinutes(9), camera = "2")
        older.saveTest("0", "darkNoise", r)
        newer.saveTest("0", "darkNoise", r)
        assertEquals(newer.runDir, CalibrationRunStore.latestUnfinished(root, "0", flows)!!.runDir)
        assertNotEquals(other.runDir, CalibrationRunStore.latestUnfinished(root, "0", flows)!!.runDir)
        for (s in listOf(older, newer)) s.saveTest("0", "flatField", r)
        assertNull(CalibrationRunStore.latestUnfinished(root, "0", flows))
    }
}

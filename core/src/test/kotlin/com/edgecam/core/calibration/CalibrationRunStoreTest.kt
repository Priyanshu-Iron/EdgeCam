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

    private val sessions = mapOf("dark" to setOf("darkNoise", "darkLadder"), "flat" to setOf("flatField"))

    private fun createIn(root: java.io.File, at: java.time.LocalDateTime, session: String?, camera: String = "0") =
        CalibrationRunStore.create(root, at, camera, "1.0", "moto", "fp", session)

    @Test fun latestUnfinishedIgnoresOtherCamerasAndFinishedRuns() {
        val root = tmp.newFolder()
        val older = createIn(root, t0, "flat")
        val newer = createIn(root, t0.plusMinutes(5), "flat")
        val other = createIn(root, t0.plusMinutes(9), "flat", camera = "2")
        assertEquals(newer.runDir, CalibrationRunStore.latestUnfinished(root, "0", sessions)!!.runDir)
        assertNotEquals(other.runDir, CalibrationRunStore.latestUnfinished(root, "0", sessions)!!.runDir)
        for (s in listOf(older, newer)) s.saveTest("0", "flatField", r)
        assertNull(CalibrationRunStore.latestUnfinished(root, "0", sessions))
    }

    @Test fun finishedDarkRunAndRunningFlatRunOffersTheFlatRun() {
        val root = tmp.newFolder()
        val dark = createIn(root, t0, "dark")
        dark.saveTest("0", "darkNoise", r)
        dark.saveTest("0", "darkLadder", r)
        val flat = createIn(root, t0.plusMinutes(5), "flat")
        assertEquals(flat.runDir, CalibrationRunStore.latestUnfinished(root, "0", sessions)!!.runDir)
        flat.saveTest("0", "flatField", r)
        assertNull(CalibrationRunStore.latestUnfinished(root, "0", sessions))
    }

    @Test fun interruptedDarkRunStaysResumableAfterFlatRunFinishes() {
        val root = tmp.newFolder()
        val dark = createIn(root, t0, "dark")
        dark.saveTest("0", "darkNoise", r)
        val flat = createIn(root, t0.plusMinutes(5), "flat")
        flat.saveTest("0", "flatField", r)
        val found = CalibrationRunStore.latestUnfinished(root, "0", sessions)!!
        assertEquals(dark.runDir, found.runDir)
        assertEquals("dark", found.manifest().session)
    }

    @Test fun oldManifestWithoutSessionIsNotOffered() {
        val root = tmp.newFolder()
        val old = createIn(root, t0, null)
        val json = java.io.File(old.runDir, "calibration_run.json")
        json.writeText(json.readText().lines().filterNot { it.contains("\"session\"") }.joinToString("\n"))
        assertNull(CalibrationRunStore.open(old.runDir).manifest().session)
        assertNull(CalibrationRunStore.latestUnfinished(root, "0", sessions))
    }
}

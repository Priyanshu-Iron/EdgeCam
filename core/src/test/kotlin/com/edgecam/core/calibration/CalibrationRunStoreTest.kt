package com.edgecam.core.calibration

import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import com.edgecam.core.probe.ProbeFailure
import com.edgecam.core.probe.ProbeRunner
import com.edgecam.core.probe.ProbeTest
import java.time.LocalDateTime
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
    // A finished step always carries its sets (possibly none); a result without them is incomplete (I1).
    private val r = TestResult(Verdict.WORKS, evidence = CalibrationRunJson.setsEvidence(emptyList()))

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

    // ---- I1: sets captured before a camera error, a timeout or an exception are kept, and Continue retries the step

    private fun rec(iso: Int, folder: String) = CalibrationSetRecord(
        SetKind.LADDER, iso, 1_000_000_000, ExposureRoute.VENDOR_E, folder = folder, framesRequested = 6, framesSaved = 6,
        status = SetStatus.OK,
    )
    private val two = listOf(rec(1600, "b1"), rec(6400, "b2"))

    @Test fun failureAfterProgressKeepsTheSetsAndStaysResumable() {
        val root = tmp.newFolder()
        val s = createIn(root, t0, "dark")
        s.saveTest("0", "darkNoise", TestResult(Verdict.WORKS, evidence = CalibrationRunJson.setsEvidence(emptyList())))
        s.saveProgress("0", "darkLadder", CalibrationRunJson.setsEvidence(two))
        assertEquals(setOf("darkNoise"), s.savedTests("0"))
        s.saveTest("0", "darkLadder", TestResult(Verdict.DOES_NOT_WORK, reason = "camera error", evidence = JsonObject(mapOf("errorCode" to JsonPrimitive(3)))))
        val saved = s.manifest().steps.getValue("darkLadder")
        assertEquals(Verdict.DOES_NOT_WORK, saved.verdict)
        assertEquals(two, CalibrationRunJson.sets(saved))
        assertEquals(JsonPrimitive(3), saved.evidence["errorCode"])
        assertEquals(JsonPrimitive(true), saved.evidence["incomplete"])
        assertEquals(setOf("darkNoise"), s.savedTests("0"))
        assertEquals(two, s.incompleteSets("darkLadder"))
        assertEquals(s.runDir, CalibrationRunStore.latestUnfinished(root, "0", sessions)!!.runDir)
    }

    @Test fun completeResultFinishesTheStep() {
        val root = tmp.newFolder()
        val s = createIn(root, t0, "flat")
        s.saveProgress("0", "flatField", CalibrationRunJson.setsEvidence(two))
        s.saveTest("0", "flatField", TestResult(Verdict.WORKS, evidence = CalibrationRunJson.setsEvidence(two)))
        assertEquals(setOf("flatField"), s.savedTests("0"))
        assertEquals(emptyList<CalibrationSetRecord>(), s.incompleteSets("flatField"))
        assertNull(CalibrationRunStore.latestUnfinished(root, "0", sessions))
    }

    @Test fun resultWithoutSetsIsIncompleteEvenWithoutProgress() {
        val s = createIn(tmp.newFolder(), t0, "flat")
        s.saveTest("0", "flatField", TestResult(Verdict.INCONCLUSIVE, reason = "IllegalStateException: no RAW size"))
        val saved = s.manifest().steps.getValue("flatField")
        assertEquals(emptyList<CalibrationSetRecord>(), CalibrationRunJson.sets(saved))
        assertEquals(JsonPrimitive(true), saved.evidence["incomplete"])
        assertEquals(emptySet<String>(), s.savedTests("0"))
    }

    private fun stepThatFails(name: String, saved: CalibrationRunStore, failure: suspend () -> Nothing, ran: MutableList<String>) = object : ProbeTest {
        override val name = name
        override val timeoutMs = 1_000L
        override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
            ran += name
            saved.saveProgress(cameraId, name, CalibrationRunJson.setsEvidence(two.take(1)))
            saved.saveProgress(cameraId, name, CalibrationRunJson.setsEvidence(two))
            failure()
        }
    }

    @Test fun runnerCameraErrorKeepsSetsAndContinueRetries() = runTest {
        val root = tmp.newFolder()
        val s = createIn(root, t0, "dark")
        val ran = mutableListOf<String>()
        val failing = stepThatFails("darkLadder", s, { throw ProbeFailure(4, "camera device error") }, ran)
        ProbeRunner(listOf(failing), s, MutableStateFlow(false)) { testScheduler.currentTime }.runAll("0", resume = true)
        val saved = s.manifest().steps.getValue("darkLadder")
        assertEquals(Verdict.DOES_NOT_WORK, saved.verdict)
        assertEquals(two, CalibrationRunJson.sets(saved))
        assertEquals(JsonPrimitive(4), saved.evidence["errorCode"])
        ProbeRunner(listOf(failing), s, MutableStateFlow(false)) { testScheduler.currentTime }.runAll("0", resume = true)
        assertEquals(listOf("darkLadder", "darkLadder"), ran)
    }

    @Test fun runnerTimeoutKeepsSets() = runTest {
        val s = createIn(tmp.newFolder(), t0, "dark")
        val hangs = stepThatFails("darkLadder", s, { awaitCancellation() }, mutableListOf())
        ProbeRunner(listOf(hangs), s, MutableStateFlow(false)) { testScheduler.currentTime }.runAll("0", resume = true)
        val saved = s.manifest().steps.getValue("darkLadder")
        assertEquals("timeout", saved.reason)
        assertEquals(two, CalibrationRunJson.sets(saved))
        assertEquals(JsonPrimitive(true), saved.evidence["incomplete"])
        assertEquals(emptySet<String>(), s.savedTests("0"))
    }

    // ---- I6: a run folder that cannot be created is an error, never an endless loop

    @Test(timeout = 10_000) fun unwritableRootThrows() {
        val root = tmp.newFolder("ro")
        assertTrue(root.setWritable(false))
        try {
            val e = assertThrows(java.io.IOException::class.java) { create(root) }
            assertTrue(e.message, e.message!!.contains("Cannot create run folder"))
        } finally {
            root.setWritable(true)
        }
    }

    @Test(timeout = 10_000) fun runsRootThatIsAFileThrows() {
        val file = tmp.newFile("runs")
        assertThrows(java.io.IOException::class.java) { create(file) }
    }
}

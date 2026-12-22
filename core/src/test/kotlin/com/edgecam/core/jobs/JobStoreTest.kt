package com.edgecam.core.jobs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal fun sampleJob(id: String, created: Long = 1, state: JobState = JobState.QUEUED, input: JobInput = JobInput("memory")) =
    JobRecord(
        jobId = id, createdAtMs = created, state = state, cameraId = "0", input = input, hotPath = input.kind,
        paramsJson = "{}", rotationDegrees = 90, keepRaw = false, keepInputBurst = false, calibrationDir = null,
    )

class JobStoreTest {
    private val dir: File = Files.createTempDirectory("jobs").toFile().also { it.deleteOnExit() }
    private val now = Instant.parse("2026-12-11T10:20:30.456Z").toEpochMilli()

    @Test fun jobIdFormatAndCollision() {
        val store = JobStore(dir)
        assertEquals("20261211-102030-456", store.newJobId(now))
        store.write(sampleJob("20261211-102030-456"))
        assertEquals("20261211-102030-456-2", store.newJobId(now))
        store.write(sampleJob("20261211-102030-456-2"))
        assertEquals("20261211-102030-456-3", store.newJobId(now))
    }

    @Test fun roundTripsEveryField() {
        val store = JobStore(dir)
        val r = sampleJob("j1", 5, JobState.DONE, JobInput("folder", "/x/y")).copy(
            attempts = 1, calibration = "store", fNumber = 1.8, focalLengthMm = 6.9, outputUri = "content://a", rawUri = "content://b",
            ultraHdr = true, framesUsed = 8, longFrame = true, ringFps = 29.5, peakRssBytes = 123456789012L, thermalStatus = 2,
            warnings = listOf("w1", "w2"), error = "e",
            timings = JobTimings(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11),
            pipelineReport = buildJsonObject { put("referenceRule", "nearestShutter3") }, tunedParamsVersion = 1,
        )
        store.write(r)
        assertEquals(listOf(r), store.all())
        assertEquals(emptyList(), store.problems)
    }

    @Test fun readsRecordsFromBeforeTunedParams() {
        val store = JobStore(dir)
        store.write(sampleJob("old"))
        val file = File(dir, "old.json")
        file.writeText(JsonObject(Json.parseToJsonElement(file.readText()).jsonObject - "tunedParamsVersion").toString())
        assertEquals(listOf(sampleJob("old")), store.all())
    }

    @Test fun sortsAndSkipsBadFiles() {
        val store = JobStore(dir)
        store.write(sampleJob("b", 2)); store.write(sampleJob("a", 2)); store.write(sampleJob("c", 1))
        File(dir, "broken.json").writeText("{")
        assertEquals(listOf("c", "a", "b"), store.all().map { it.jobId })
        assertEquals(listOf("broken.json"), store.problems)
    }

    @Test fun noTempFileAfterWriteAndDeleteWorks() {
        val store = JobStore(dir)
        store.write(sampleJob("a"))
        assertTrue(dir.list()!!.none { it.endsWith(".tmp") })
        store.delete("a")
        assertEquals(emptyList(), store.all())
    }

    @Test fun nightPlanRoundTrips() {
        val plan = com.edgecam.core.night.NightPlan(
            frame = com.edgecam.core.hdr.ExposurePart(120_000_000, 5_333), frames = 12, frameDurationNs = 120_000_000,
            captureNs = 1_440_000_000, tripod = false, motionLimited = true, exposureLimited = false, deficit = 2.0, autoProduct = 1e9,
            motion = com.edgecam.core.night.MotionEstimate(25.0, com.edgecam.core.night.MotionSource.FLOW, false, 25.0, 25.0, null, 1.0),
            viewfinder = com.edgecam.core.hdr.ExposurePart(33_333_333, 25_600), viewfinderFrameDurationNs = 33_333_333,
            previewBoost = 150, viewfinderDarker = false,
        )
        val store = JobStore(dir)
        val r = sampleJob("n1").copy(mode = "night", nightPlan = kotlinx.serialization.json.Json.encodeToJsonElement(
            com.edgecam.core.night.NightPlan.serializer(), plan))
        store.write(r)
        val back = store.all().first { it.jobId == "n1" }
        assertEquals(r, back)
        assertEquals(plan, kotlinx.serialization.json.Json.decodeFromJsonElement(
            com.edgecam.core.night.NightPlan.serializer(), back.nightPlan!!))
        assertEquals(null, sampleJob("o").nightPlan)
    }
}

package com.edgecam.processing

import com.edgecam.core.jobs.JobInput
import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.jobs.JobState
import com.edgecam.core.jobs.JobStore
import com.edgecam.core.jobs.MemoryInputRegistry
import com.edgecam.core.jpeg.ExifFields
import com.edgecam.pipelinejni.GainMapInfo
import com.edgecam.pipelinejni.ImageSize
import com.edgecam.pipelinejni.PipelineResult
import com.edgecam.pipelinejni.PipelineStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** ProcessingJobs (the hub without Android): queue + HdrJobRunner + input disposal + service starts. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProcessingJobsTest {
    private val tmp: File = Files.createTempDirectory("jobs").toFile().also { it.deleteOnExit() }
    private val storeDir = File(tmp, "jobs")
    private val keptDir = File(tmp, "bursts")
    private val inputs = MemoryInputRegistry<ShotInput>()
    private var serviceStarts = 0
    private var pool = 2   // free frame buffers


    /** Throws OutOfMemoryError while preparing the jobs in [oomFor]; [failFor] runs refuse with "bad". */
    private class Gateway(val oomFor: Set<String> = emptySet(), val failFor: Set<String> = emptySet()) : PipelineGateway {
        var current = ""
        val prepared = mutableListOf<String>()
        override fun prepareMemory(input: ShotInput): PreparedJob {
            if (input.manifestJson in oomFor) throw OutOfMemoryError("Failed to allocate")
            prepared += input.manifestJson
            current = input.manifestJson
            return job()
        }
        override fun prepareFolder(folder: String, shutterNs: Long): PreparedJob {
            prepared += File(folder).name
            current = File(folder).name
            return job()
        }
        private fun job() = object : PreparedJob {
            val refuse = current in failFor
            override fun run(calibrationDir: String?, paramsJson: String, rotationDegrees: Int) =
                if (refuse) PipelineResult(PipelineStatus("invalidInput", "bad"))
                else PipelineResult(PipelineStatus("ok", ""), finished = ImageSize(4, 4))
            override fun copyRgba(dst: ByteBuffer, rowBytes: Int) = true
            override fun copyGainMap(dst: ByteBuffer, rowBytes: Int) = true
            override fun writeLinearDng(path: String): String? = null
            override fun close() {}
        }
    }

    private val writer = object : UltraHdrWriter {
        override fun encode(rgba: ByteBuffer, width: Int, height: Int, gain: ByteBuffer?, gainInfo: GainMapInfo?) =
            EncodedImage(UltraHdrBytes.plain())
    }
    private val saver = object : MediaSaver {
        var n = 0
        override fun saveJpeg(displayName: String, bytes: ByteArray) = "content://media/${++n}"
        override fun saveDng(displayName: String, file: File) = "content://media/dng"
    }

    private val inputsDir = File(tmp, "hdr-inputs")
    private val warnings = mutableListOf<String>()

    /** [sweep]: pass hdr-inputs/ for the start-up sweep (off by default: these tests make folders before the hub). */
    private fun TestScope.jobs(gateway: PipelineGateway, scope: CoroutineScope = this, sweep: Boolean = false) = ProcessingJobs(
        storeDir = storeDir, inputs = inputs, scope = scope, startService = { serviceStarts++ },
        cleanup = InputCleanup(inputs, keptDir), now = { testScheduler.currentTime },
        warn = { warnings += it }, inputsDir = inputsDir.takeIf { sweep },
    ) { checkpoint ->
        HdrJobRunner(
            gateway, writer, saver, inputs,
            exifFor = { _, _ -> ExifFields("m", "m", "s", LocalDateTime.of(2026, 1, 1, 0, 0), 1, 1, null, null) },
            now = { 0L }, peakRss = { null }, cacheDir = tmp, thermalStatus = { null },
            checkpoint = checkpoint,
        )
    }

    private fun input(tag: String): ShotInput {
        pool--
        return ShotInput(tag, "{}", listOf(ByteBuffer.allocateDirect(2).order(ByteOrder.LITTLE_ENDIAN)), 0L) { pool++ }
    }

    private fun record(id: String, created: Long, kind: String = "memory", folder: String? = null, keep: Boolean = false) = JobRecord(
        jobId = id, createdAtMs = created, state = JobState.QUEUED, cameraId = "0", input = JobInput(kind, folder),
        hotPath = kind, paramsJson = "{}", rotationDegrees = 0, keepRaw = false, keepInputBurst = keep, calibrationDir = null,
    )

    private fun folder(name: String) = File(tmp, "hdr-inputs/$name").also { it.mkdirs(); File(it, "burst.json").writeText("{}") }

    @Test fun outOfMemoryFailsAndNextJobRuns() = runTest(StandardTestDispatcher()) {
        val gateway = Gateway(oomFor = setOf("a"))
        val jobs = jobs(gateway)
        jobs.submitMemory(input("a"), record("a", 1))
        jobs.submitMemory(input("b"), record("b", 2))
        assertEquals(0, pool)
        jobs.queue.awaitIdle()
        val by = JobStore(storeDir).all().associateBy { it.jobId }
        assertEquals(JobState.FAILED, by.getValue("a").state)
        assertEquals("out of memory", by.getValue("a").error)
        assertEquals(JobState.DONE, by.getValue("b").state, by.getValue("b").error)
        assertEquals(listOf("b"), gateway.prepared)
        assertEquals(2, pool, "every buffer back in the pool")
    }

    @Test fun recoveredJobsStartTheService() = runTest(StandardTestDispatcher()) {
        val f = folder("r1")
        JobStore(storeDir).write(record("r1", 1, "folder", f.path).copy(state = JobState.RUNNING, attempts = 1))
        val jobs = jobs(Gateway())
        assertEquals(1, serviceStarts, "a requeued job runs in the foreground")
        jobs.queue.awaitIdle()
        assertEquals(JobState.DONE, JobStore(storeDir).all().single().state)
    }

    @Test fun noServiceWhenNothingToRecover() = runTest(StandardTestDispatcher()) {
        JobStore(storeDir).write(record("d", 1).copy(state = JobState.DONE))
        jobs(Gateway())
        assertEquals(0, serviceStarts)
    }

    @Test fun submitMemoryReleasesWhenEnqueueFails() = runTest(StandardTestDispatcher()) {
        val jobs = jobs(Gateway())
        storeDir.deleteRecursively()
        storeDir.writeText("not a directory")   // the store write now fails
        val shot = input("x")
        assertFailsWith<Exception> { jobs.submitMemory(shot, record("x", 1)) }
        assertTrue(shot.isReleased)
        assertEquals(2, pool)
        assertFalse(inputs.contains("x"))
    }

    @Test fun folderDeletedAfterDone() = runTest(StandardTestDispatcher()) {
        val f = folder("b1")
        val jobs = jobs(Gateway())
        jobs.submitFolder(record("b1", 1, "folder", f.path))
        jobs.queue.awaitIdle(); advanceUntilIdle()
        assertEquals(JobState.DONE, JobStore(storeDir).all().single().state)
        assertFalse(f.exists())
    }

    @Test fun folderKeptMovesIntoBursts() = runTest(StandardTestDispatcher()) {
        val f = folder("b2")
        val jobs = jobs(Gateway())
        jobs.submitFolder(record("b2", 1, "folder", f.path, keep = true))
        jobs.queue.awaitIdle(); advanceUntilIdle()
        assertFalse(f.exists())
        assertTrue(File(keptDir, "b2/burst.json").isFile)
    }

    @Test fun folderDeletedWhenJobFails() = runTest(StandardTestDispatcher()) {
        val f = folder("b3")
        val jobs = jobs(Gateway(failFor = setOf("b3")))
        jobs.submitFolder(record("b3", 1, "folder", f.path))
        jobs.queue.awaitIdle(); advanceUntilIdle()
        assertEquals("bad", JobStore(storeDir).all().single().error)
        assertFalse(f.exists(), "a failed job is final: its input goes")
    }

    @Test fun folderDeletedWhenRecoveryFailsIt() = runTest(StandardTestDispatcher()) {
        val f = folder("b4")
        JobStore(storeDir).write(record("b4", 1, "folder", f.path).copy(state = JobState.RUNNING, attempts = 2))
        jobs(Gateway())
        advanceUntilIdle()
        assertEquals("stopped twice while processing", JobStore(storeDir).all().single().error)
        assertFalse(f.exists())
    }

    @Test fun checkpointStoresUriWhileRunning() = runTest(StandardTestDispatcher()) {
        val jobs = jobs(Gateway())
        jobs.checkpoint(record("c", 1).copy(state = JobState.DONE, outputUri = "content://media/7"))   // unknown id: ignored
        jobs.submitMemory(input("c"), record("c", 1))
        jobs.checkpoint(record("c", 1).copy(state = JobState.DONE, outputUri = "content://media/7", attempts = 5))
        val r = JobStore(storeDir).all().single()
        assertEquals("content://media/7", r.outputUri)
        assertEquals(JobState.QUEUED, r.state, "a checkpoint never changes state or attempts")
        assertEquals(0, r.attempts)
        jobs.queue.awaitIdle()
    }

    @Test fun startupDisposesFinishedInputsAndSweepsOrphans_idempotently() = runTest(StandardTestDispatcher()) {
        val done = folder("done")          // DONE, crash before disposal: deleted
        val failedKept = folder("kept")    // FAILED with Keep input burst: moved to bursts/
        val queued = folder("queued")      // still queued: untouched
        val orphan = folder("orphan")      // no record (pruned, or cancelled while written): deleted
        val store = JobStore(storeDir)
        store.write(record("d", 1, "folder", done.path).copy(state = JobState.DONE, outputUri = "content://media/1"))
        store.write(record("k", 2, "folder", failedKept.path, keep = true).copy(state = JobState.FAILED, error = "bad"))
        store.write(record("q", 3, "folder", queued.path))
        store.write(record("m", 4).copy(state = JobState.DONE, outputUri = "content://media/2")) // memory: nothing on disk

        jobs(Gateway(), sweep = true)   // the worker has not run yet (StandardTestDispatcher)
        assertFalse(done.exists())
        assertFalse(failedKept.exists())
        assertTrue(File(keptDir, "kept/burst.json").isFile, "kept, not deleted")
        assertTrue(queued.isDirectory, "a queued job keeps its input")
        assertFalse(orphan.exists())
        assertEquals(listOf("queued"), inputsDir.list()!!.toList())
        assertTrue(warnings.isEmpty(), warnings.toString())
        val before = JobStore(storeDir).all().associateBy { it.jobId }

        // A second start-up changes nothing (the queued job has still not run).
        jobs(Gateway(), sweep = true)
        assertEquals(listOf("queued"), inputsDir.list()!!.toList())
        assertTrue(File(keptDir, "kept/burst.json").isFile)
        assertEquals(before, JobStore(storeDir).all().associateBy { it.jobId })
        assertTrue(warnings.isEmpty(), warnings.toString())

        advanceUntilIdle()
        assertFalse(queued.exists(), "the queued job ran and its input was disposed of as usual")
    }

    @Test fun startupDoesNotRepeatAWarning() = runTest(StandardTestDispatcher()) {
        // A kept burst whose destination already exists cannot be moved: one warning on the record, not one per start.
        val f = folder("dup")
        File(keptDir, "dup").mkdirs()
        JobStore(storeDir).write(record("x", 1, "folder", f.path, keep = true).copy(state = JobState.DONE, outputUri = "u"))
        jobs(Gateway(), sweep = true)
        jobs(Gateway(), sweep = true)
        val r = JobStore(storeDir).all().single()
        assertEquals(1, r.warnings.count { it.startsWith("input burst not moved") }, r.warnings.toString())
        assertTrue(f.isDirectory, "a kept burst is never swept")
    }
}

package com.edgecam.core.jobs

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class JobQueueTest {
    private val dir: File = Files.createTempDirectory("queue").toFile().also { it.deleteOnExit() }
    private val store = JobStore(dir)

    private class FakeRunner : JobRunner {
        val order = mutableListOf<String>()
        var concurrent = 0
        var maxConcurrent = 0
        var gate: CompletableDeferred<Unit>? = null
        var throwFor: String? = null
        override suspend fun run(job: JobRecord): JobRecord {
            concurrent++; maxConcurrent = maxOf(maxConcurrent, concurrent)
            order += job.jobId
            try {
                gate?.let { g -> gate = null; g.await() }
                if (job.jobId == throwFor) throw IllegalStateException("boom")
                return job.copy(state = JobState.DONE, outputUri = "uri-${job.jobId}")
            } finally { concurrent-- }
        }
    }

    private fun TestScope.queue(runner: JobRunner, keep: Int = 200, mem: (String) -> Boolean = { true }, folder: (String) -> Boolean = { true }) =
        JobQueue(store, runner, this, mem, folder, keep)

    @Test fun runsInOrder() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val runner = FakeRunner().also { it.gate = gate }
        val q = queue(runner)
        q.enqueue(sampleJob("first", 3)); runCurrent()
        q.enqueue(sampleJob("one", 1)); q.enqueue(sampleJob("two", 2)); runCurrent()
        assertEquals(listOf("first"), runner.order)
        gate.complete(Unit)
        q.awaitIdle()
        assertEquals(listOf("first", "one", "two"), runner.order)
        assertEquals(1, runner.maxConcurrent)
        assertEquals(listOf("first", "two", "one"), q.jobs.value.map { it.jobId })   // newest first by createdAtMs
    }

    @Test fun persistsTransitions() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val runner = FakeRunner().also { it.gate = gate }
        val q = queue(runner)
        q.enqueue(sampleJob("a", 1)); runCurrent()
        val running = store.all().single()
        assertEquals(JobState.RUNNING, running.state); assertEquals(1, running.attempts)
        gate.complete(Unit); q.awaitIdle()
        val done = store.all().single()
        assertEquals(JobState.DONE, done.state); assertEquals("uri-a", done.outputUri)
    }

    @Test fun runnerThrows() = runTest(StandardTestDispatcher()) {
        val runner = FakeRunner().also { it.throwFor = "bad" }
        val q = queue(runner)
        q.enqueue(sampleJob("bad", 1)); q.enqueue(sampleJob("good", 2))
        q.awaitIdle()
        val by = store.all().associateBy { it.jobId }
        assertEquals(JobState.FAILED, by.getValue("bad").state)
        assertEquals("IllegalStateException: boom", by.getValue("bad").error)
        assertEquals(JobState.DONE, by.getValue("good").state)
    }

    @Test fun recovery() = runTest(StandardTestDispatcher()) {
        val folder = JobInput("folder", "/present")
        store.write(sampleJob("r1", 1, JobState.RUNNING, folder).copy(attempts = 1))
        store.write(sampleJob("r2", 2, JobState.RUNNING, folder).copy(attempts = 2))
        store.write(sampleJob("q3", 3, JobState.QUEUED, JobInput("folder", "/missing")))
        store.write(sampleJob("m4", 4, JobState.QUEUED, JobInput("memory")))
        val done = sampleJob("d5", 5, JobState.DONE).copy(outputUri = "u")
        store.write(done)
        val runner = FakeRunner()
        val q = queue(runner, mem = { false }, folder = { it == "/present" })
        val changed = q.recover()
        assertEquals(setOf("r1", "r2", "q3", "m4"), changed.map { it.jobId }.toSet())
        q.awaitIdle()
        val by = store.all().associateBy { it.jobId }
        assertEquals(listOf("r1"), runner.order)
        assertEquals(JobState.DONE, by.getValue("r1").state)
        assertEquals(2, by.getValue("r1").attempts)
        assertEquals("stopped twice while processing", by.getValue("r2").error)
        assertEquals("input folder missing", by.getValue("q3").error)
        assertEquals("input was in memory when the app stopped", by.getValue("m4").error)
        assertEquals(done, by.getValue("d5"))
        assertTrue(by.values.filter { it.jobId in setOf("r2", "q3", "m4") }.all { it.state == JobState.FAILED })
    }

    @Test fun prunes() = runTest(StandardTestDispatcher()) {
        for (i in 1..205) store.write(sampleJob("d%03d".format(i), i.toLong(), JobState.DONE))
        val q = queue(FakeRunner(), keep = 200)
        q.recover()
        val ids = store.all().map { it.jobId }
        assertEquals(200, ids.size)
        assertTrue((1..5).none { "d%03d".format(it) in ids })
        assertEquals(200, q.jobs.value.size)
    }

    @Test fun activeCount() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val runner = FakeRunner().also { it.gate = gate }
        val q = queue(runner)
        q.enqueue(sampleJob("a", 1)); q.enqueue(sampleJob("b", 2)); runCurrent()
        assertEquals(2, q.active.value)
        gate.complete(Unit); q.awaitIdle()
        assertEquals(0, q.active.value)
    }

    @Test fun updateKeepsShutterReady() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val runner = FakeRunner().also { it.gate = gate }
        val q = queue(runner)
        q.enqueue(sampleJob("a", 1)); runCurrent()
        q.update("a") { it.copy(timings = it.timings.copy(shutterReadyNs = 77)) }
        gate.complete(Unit); q.awaitIdle()
        assertEquals(77L, store.all().single().timings.shutterReadyNs)
    }

    /** A worker scope apart from the test's, so an Error escaping the worker is caught here instead of failing runTest. */
    private fun TestScope.isolatedScope(caught: MutableList<Throwable>) =
        CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob() + CoroutineExceptionHandler { _, e -> caught += e })

    /** Throws an Error for job "e", completes every other job. */
    private class ErrorRunner : JobRunner {
        val ran = mutableListOf<String>()
        override suspend fun run(job: JobRecord): JobRecord {
            ran += job.jobId
            if (job.jobId == "e") throw StackOverflowError("deep")
            return job.copy(state = JobState.DONE)
        }
    }

    @Test fun runnerErrorMarksFailed() = runTest(StandardTestDispatcher()) {
        val caught = mutableListOf<Throwable>()
        val runner = ErrorRunner()
        val finished = mutableListOf<String>()
        val q = JobQueue(store, runner, isolatedScope(caught), { true }, { true }, onFinished = { finished += it.jobId })
        q.enqueue(sampleJob("e", 1)); q.enqueue(sampleJob("next", 2))
        advanceUntilIdle()
        val by = store.all().associateBy { it.jobId }
        assertEquals(JobState.FAILED, by.getValue("e").state)
        assertEquals("StackOverflowError: deep", by.getValue("e").error)
        assertEquals(JobState.DONE, by.getValue("next").state, "the worker restarts for the remaining job")
        assertEquals(listOf("e", "next"), runner.ran)
        assertEquals(listOf("e", "next"), finished)
        assertEquals(0, q.active.value)
        assertTrue(caught.single() is StackOverflowError, "the Error is rethrown")
    }

    @Test fun cancelledWorkerMarksFailed() = runTest(StandardTestDispatcher()) {
        val caught = mutableListOf<Throwable>()
        val scope = isolatedScope(caught)
        val runner = FakeRunner().also { it.gate = CompletableDeferred() }
        val q = JobQueue(store, runner, scope, { true }, { true })
        q.enqueue(sampleJob("c", 1)); runCurrent()
        assertEquals(JobState.RUNNING, store.all().single().state)
        scope.cancel()
        advanceUntilIdle()
        val r = store.all().single()
        assertEquals(JobState.FAILED, r.state)
        assertTrue(r.error.orEmpty().startsWith("cancelled while processing"), r.error)
        assertEquals(0, q.active.value)
        assertTrue(caught.isEmpty(), "cancellation is not an error")
    }

    @Test fun cancelledFolderJobRequeued() = runTest(StandardTestDispatcher()) {
        val caught = mutableListOf<Throwable>()
        val scope = isolatedScope(caught)
        val runner = FakeRunner().also { it.gate = CompletableDeferred() }
        val finished = mutableListOf<String>()
        val q = JobQueue(store, runner, scope, { true }, { true }, onFinished = { finished += it.jobId })
        q.enqueue(sampleJob("f", 1, input = JobInput("folder", "/in/f"))); runCurrent()
        scope.cancel()
        advanceUntilIdle()
        val r = store.all().single()
        assertEquals(JobState.QUEUED, r.state, "input still on disk: back to the queue")
        assertEquals(1, r.attempts, "the attempt still counts toward the cap of 2")
        assertNull(r.error)
        assertTrue(finished.isEmpty(), "not finished, so its input is kept")
    }

    @Test fun onFinishedSeesWrittenRecord() = runTest(StandardTestDispatcher()) {
        val seen = mutableListOf<JobState>()
        val q = JobQueue(store, FakeRunner(), this, { true }, { true }, onFinished = { r ->
            seen += store.all().single { it.jobId == r.jobId }.state
        })
        q.enqueue(sampleJob("a", 1)); q.awaitIdle(); runCurrent()
        assertEquals(listOf(JobState.DONE), seen, "the DONE record is on disk before the input is disposed of")
    }

    @Test fun recoveryRequeuesSavedJobsAndFinishesFailed() = runTest(StandardTestDispatcher()) {
        store.write(sampleJob("saved", 1, JobState.RUNNING, JobInput("folder", "/gone")).copy(attempts = 2, outputUri = "content://1"))
        store.write(sampleJob("twice", 2, JobState.RUNNING, JobInput("folder", "/present")).copy(attempts = 2))
        val finished = mutableListOf<String>()
        val runner = FakeRunner()
        val q = JobQueue(store, runner, this, { false }, { it == "/present" }, onFinished = { finished += it.jobId })
        q.recover()
        q.awaitIdle(); runCurrent()
        assertEquals(listOf("saved"), runner.order, "a saved job is rerun to finish its record, whatever its input")
        assertEquals("stopped twice while processing", store.all().single { it.jobId == "twice" }.error)
        assertEquals(listOf("twice", "saved"), finished)
    }
}

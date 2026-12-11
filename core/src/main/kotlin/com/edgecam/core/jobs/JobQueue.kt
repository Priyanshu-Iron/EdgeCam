package com.edgecam.core.jobs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

interface JobRunner {
    /** Returns the record with state DONE or FAILED. */
    suspend fun run(job: JobRecord): JobRecord
}

class JobQueue(
    private val store: JobStore,
    private val runner: JobRunner,
    private val scope: CoroutineScope,
    private val memoryInputPresent: (String) -> Boolean,
    private val folderExists: (String) -> Boolean = { File(it).isDirectory },
    private val keep: Int = 200,
) {
    private val lock = Any()
    private val records = LinkedHashMap<String, JobRecord>()
    private var workerRunning = false

    private val _jobs = MutableStateFlow<List<JobRecord>>(emptyList())
    private val _active = MutableStateFlow(0)
    val jobs: StateFlow<List<JobRecord>> = _jobs
    val active: StateFlow<Int> = _active

    fun recover(): List<JobRecord> {
        val changed = mutableListOf<JobRecord>()
        synchronized(lock) {
            records.clear()
            for (r in store.all()) {
                val fixed = recoverOne(r)
                if (fixed != r) { store.write(fixed); changed += fixed }
                records[fixed.jobId] = fixed
            }
            prune()
            publish()
        }
        startWorker()
        return changed
    }

    private fun recoverOne(r: JobRecord): JobRecord {
        if (r.state != JobState.QUEUED && r.state != JobState.RUNNING) return r
        fun fail(msg: String) = r.copy(state = JobState.FAILED, error = msg)
        if (r.input.kind == "memory") {
            if (!memoryInputPresent(r.jobId)) return fail("input was in memory when the app stopped")
        } else {
            val folder = r.input.folder
            if (folder == null || !folderExists(folder)) return fail("input folder missing")
        }
        if (r.state == JobState.RUNNING) {
            if (r.attempts >= 2) return fail("stopped twice while processing")
            return r.copy(state = JobState.QUEUED)
        }
        return r
    }

    private fun prune() {
        val finished = records.values.filter { it.state == JobState.DONE || it.state == JobState.FAILED }
            .sortedWith(compareByDescending<JobRecord> { it.createdAtMs }.thenByDescending { it.jobId })
        for (r in finished.drop(keep)) {
            store.delete(r.jobId)
            records.remove(r.jobId)
        }
    }

    fun enqueue(job: JobRecord) {
        val queued = job.copy(state = JobState.QUEUED)
        synchronized(lock) {
            store.write(queued)
            records[queued.jobId] = queued
            publish()
        }
        startWorker()
    }

    fun update(jobId: String, change: (JobRecord) -> JobRecord) {
        synchronized(lock) {
            val current = records[jobId] ?: return
            val next = change(current).copy(jobId = jobId)
            store.write(next)
            records[jobId] = next
            publish()
        }
    }

    suspend fun awaitIdle() { _active.first { it == 0 } }

    private fun publish() {
        _jobs.value = records.values.sortedWith(compareByDescending<JobRecord> { it.createdAtMs }.thenByDescending { it.jobId })
        _active.value = records.values.count { it.state == JobState.QUEUED || it.state == JobState.RUNNING }
    }

    private fun startWorker() {
        synchronized(lock) {
            if (workerRunning || records.values.none { it.state == JobState.QUEUED }) return
            workerRunning = true
        }
        scope.launch { work() }
    }

    private fun markInterrupted(jobId: String, cause: Throwable?) {
        val error = when (cause) {
            is CancellationException -> "cancelled while processing"
            null -> "worker stopped while processing"
            else -> "${cause::class.simpleName}: ${cause.message}"
        }
        synchronized(lock) {
            val current = records[jobId] ?: return
            if (current.state != JobState.RUNNING) return
            val failed = current.copy(state = JobState.FAILED, error = error)
            store.write(failed)
            records[jobId] = failed
            publish()
        }
    }

    private suspend fun work() {
        try {
            while (true) {
                val running = synchronized(lock) {
                    val next = records.values.filter { it.state == JobState.QUEUED }
                        .minWithOrNull(compareBy({ it.createdAtMs }, { it.jobId }))
                    if (next == null) { workerRunning = false; return }
                    val r = next.copy(state = JobState.RUNNING, attempts = next.attempts + 1)
                    store.write(r)
                    records[r.jobId] = r
                    publish()
                    r
                }
                // Set once the runner's outcome is stored. If the runner throws an Error or the worker is cancelled,
                // the finally below marks the record FAILED rather than leaving it RUNNING (the Error still propagates).
                var settled = false
                var thrown: Throwable? = null
                try {
                    val result = try {
                        runner.run(running)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        running.copy(state = JobState.FAILED, error = "${e::class.simpleName}: ${e.message}")
                    }
                    synchronized(lock) {
                        val current = records[running.jobId] ?: running
                        var done = result.copy(jobId = running.jobId)
                        if (done.state != JobState.DONE && done.state != JobState.FAILED) {
                            done = done.copy(state = JobState.FAILED, error = "runner returned state ${done.state}")
                        }
                        // update() may have set shutterReadyNs while the runner worked.
                        if (done.timings.shutterReadyNs == null && current.timings.shutterReadyNs != null) {
                            done = done.copy(timings = done.timings.copy(shutterReadyNs = current.timings.shutterReadyNs))
                        }
                        store.write(done)
                        records[done.jobId] = done
                        prune()
                        publish()
                    }
                    settled = true
                } catch (t: Throwable) {
                    thrown = t
                    throw t
                } finally {
                    if (!settled) markInterrupted(running.jobId, thrown)
                }
            }
        } finally {
            synchronized(lock) {
                // Cancelled or crashed: allow a later start.
                workerRunning = false
            }
        }
    }
}

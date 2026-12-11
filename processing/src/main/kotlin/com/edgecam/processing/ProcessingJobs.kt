package com.edgecam.processing

import com.edgecam.core.jobs.JobQueue
import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.jobs.JobRunner
import com.edgecam.core.jobs.JobStore
import com.edgecam.core.jobs.MemoryInputRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * The Android-free part of [ProcessingHub], so it can be tested on the JVM: the store and queue, recovery once at
 * construction (starting the service when recovery left work), submission, checkpoints and input disposal.
 * [runnerFor] builds the runner given the checkpoint function that writes progress into the queue.
 * [scope] should be a SupervisorJob scope with an exception handler, so an Error in one job does not end the queue.
 */
class ProcessingJobs(
    storeDir: File,
    private val inputs: MemoryInputRegistry<ShotInput>,
    scope: CoroutineScope,
    private val startService: () -> Unit,
    private val cleanup: InputCleanup,
    private val now: () -> Long,
    private val warn: (String) -> Unit,
    runnerFor: (checkpoint: (JobRecord) -> Unit) -> JobRunner,
) {
    val queue: JobQueue = JobQueue(
        JobStore(storeDir), runnerFor(::checkpoint), scope,
        memoryInputPresent = inputs::contains,
        onFinished = ::disposeInput,
    )
    val jobs: StateFlow<List<JobRecord>> = queue.jobs

    init {
        queue.recover()
        // D17/D18: requeued jobs must run in the foreground too.
        if (queue.active.value > 0) startService()
    }

    /** Registers [input] under the record's job id, enqueues the job and starts the service. */
    fun submitMemory(input: ShotInput, record: JobRecord) {
        inputs.put(record.jobId, input)
        try {
            queue.enqueue(withQueuedNs(record))
        } catch (e: Throwable) {
            // Review focus 1: a job that never got queued must still give its frames back.
            inputs.take(record.jobId)
            input.release()
            throw e
        }
        startService()
    }

    fun submitFolder(record: JobRecord) {
        queue.enqueue(withQueuedNs(record))
        startService()
    }

    fun recordShutterReady(jobId: String, ns: Long) {
        queue.update(jobId) { it.copy(timings = it.timings.copy(shutterReadyNs = ns)) }
    }

    /** Stores the runner's progress (MediaStore URIs, results) without touching state or attempts. */
    fun checkpoint(progress: JobRecord) {
        queue.update(progress.jobId) { current ->
            progress.copy(
                state = current.state, attempts = current.attempts,
                timings = progress.timings.copy(shutterReadyNs = current.timings.shutterReadyNs ?: progress.timings.shutterReadyNs),
            )
        }
    }

    private fun disposeInput(record: JobRecord) {
        val warning = cleanup.dispose(record) ?: return
        warn(warning)
        queue.update(record.jobId) { it.copy(warnings = it.warnings + warning) }
    }

    private fun withQueuedNs(record: JobRecord) =
        if (record.timings.queuedNs != null) record else record.copy(timings = record.timings.copy(queuedNs = now()))
}

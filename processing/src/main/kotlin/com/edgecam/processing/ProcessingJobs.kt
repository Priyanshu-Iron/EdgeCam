package com.edgecam.processing

import com.edgecam.core.jobs.JobQueue
import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.jobs.JobRunner
import com.edgecam.core.jobs.JobState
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
 * After recovery, [cleanUpAtStartup] disposes of finished jobs' leftover input folders and sweeps [inputsDir]
 * (hdr-inputs/) of folders no queued or running job refers to.
 */
class ProcessingJobs(
    storeDir: File,
    private val inputs: MemoryInputRegistry<ShotInput>,
    scope: CoroutineScope,
    private val startService: () -> Unit,
    private val cleanup: InputCleanup,
    private val now: () -> Long,
    private val warn: (String) -> Unit,
    private val inputsDir: File? = null,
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
        cleanUpAtStartup()
        // D17/D18: requeued jobs must run in the foreground too.
        if (queue.active.value > 0) startService()
    }

    /** Registers [input] under the record's job id, enqueues the job and starts the service. */
    fun submitMemory(input: ShotInput, record: JobRecord) {
        try {
            inputs.put(record.jobId, input)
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

    /**
     * Final review T12 (a), idempotent: a crash between a DONE or FAILED record's write and its disposal leaves the input
     * folder (about 226 MB a shot); it is disposed of now, deleted or kept as the record's keepInputBurst says. Then
     * every entry of [inputsDir] that no queued or running job (or kept burst) refers to is deleted. Only records that
     * were finished when recovery ended are touched, so the worker's own disposals never race with these.
     */
    private fun cleanUpAtStartup() {
        val snapshot = queue.jobs.value
        for (r in snapshot) {
            if (!r.isFinished() || r.input.kind != "folder") continue
            if (r.input.folder?.let { File(it).exists() } != true) continue
            val warning = cleanup.dispose(r) ?: continue
            warn(warning)
            queue.update(r.jobId) { if (warning in it.warnings) it else it.copy(warnings = it.warnings + warning) }
        }
        val dir = inputsDir ?: return
        val protected = snapshot.filter { !it.isFinished() || it.keepInputBurst }.mapNotNull { it.input.folder }.toSet()
        cleanup.sweepOrphans(dir, protected).forEach(warn)
    }

    private fun JobRecord.isFinished() = state == JobState.DONE || state == JobState.FAILED

    private fun disposeInput(record: JobRecord) {
        val warning = cleanup.dispose(record) ?: return
        warn(warning)
        queue.update(record.jobId) { it.copy(warnings = it.warnings + warning) }
    }

    private fun withQueuedNs(record: JobRecord) =
        if (record.timings.queuedNs != null) record else record.copy(timings = record.timings.copy(queuedNs = now()))
}

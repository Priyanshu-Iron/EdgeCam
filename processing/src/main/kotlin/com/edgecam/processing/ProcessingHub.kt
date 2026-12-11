package com.edgecam.processing

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.edgecam.core.jobs.JobQueue
import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.jobs.JobStore
import com.edgecam.core.jobs.MemoryInputRegistry
import com.edgecam.core.jpeg.ExifFields
import com.edgecam.pipelinejni.PipelineResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The process-wide job queue (spec 7 and 10): one per process ([get]). Creates the JobStore under
 * getExternalFilesDir(null)/jobs, recovers it once, and runs jobs one at a time with [HdrJobRunner] on a background
 * dispatcher. Submitting a job starts [ProcessingService] so the work continues with the app in the background.
 */
class ProcessingHub private constructor(context: Context) {
    private val app = context.applicationContext
    private val filesRoot: File = app.getExternalFilesDir(null) ?: app.filesDir
    private val inputs = MemoryInputRegistry<ShotInput>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val versionName: String = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName
    }.getOrNull() ?: "?"

    private val runner = HdrJobRunner(
        pipeline = NativePipelineGateway(),
        writer = PlatformUltraHdrWriter(),
        saver = MediaStoreSaver(app.contentResolver),
        inputs = inputs,
        exifFor = ::exifFor,
        now = SystemClock::elapsedRealtimeNanos,
        peakRss = PeakRss::read,
        cacheDir = app.cacheDir,
        keptBurstsDir = File(filesRoot, "bursts"),
        thermalStatus = { app.getSystemService(PowerManager::class.java)?.currentThermalStatus },
    )

    val queue: JobQueue = JobQueue(JobStore(File(filesRoot, "jobs")), runner, scope, memoryInputPresent = inputs::contains)
    val jobs: StateFlow<List<JobRecord>> = queue.jobs

    init {
        queue.recover()
    }

    /** Registers [input] under the record's job id, enqueues the job and starts the service. */
    fun submitMemory(input: ShotInput, record: JobRecord) {
        inputs.put(record.jobId, input)
        queue.enqueue(withQueuedNs(record))
        startService()
    }

    fun submitFolder(record: JobRecord) {
        queue.enqueue(withQueuedNs(record))
        startService()
    }

    fun recordShutterReady(jobId: String, ns: Long) {
        queue.update(jobId) { it.copy(timings = it.timings.copy(shutterReadyNs = ns)) }
    }

    private fun withQueuedNs(record: JobRecord) =
        if (record.timings.queuedNs != null) record
        else record.copy(timings = record.timings.copy(queuedNs = SystemClock.elapsedRealtimeNanos()))

    private fun startService() {
        try {
            app.startForegroundService(Intent(app, ProcessingService::class.java))
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (app in the background): the queue still runs in this process.
            Log.w(TAG, "could not start ProcessingService: ${e.message}")
        }
    }

    /** Spec 6.7 step 3: the reference exposure and ISO from the report, lens values from the record. */
    private fun exifFor(job: JobRecord, result: PipelineResult): ExifFields {
        val burst = (result.report as? JsonObject)?.get("burst") as? JsonObject
        return ExifFields(
            make = Build.MANUFACTURER,
            model = Build.MODEL,
            software = "EdgeCam $versionName",
            dateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(job.createdAtMs), ZoneId.systemDefault()),
            exposureNs = (burst?.get("exposureNs") as? JsonPrimitive)?.longOrNull ?: 0L,
            iso = (burst?.get("iso") as? JsonPrimitive)?.intOrNull ?: 0,
            fNumber = job.fNumber,
            focalLengthMm = job.focalLengthMm,
        )
    }

    companion object {
        private const val TAG = "ProcessingHub"
        @Volatile private var instance: ProcessingHub? = null

        fun get(context: Context): ProcessingHub =
            instance ?: synchronized(this) { instance ?: ProcessingHub(context).also { instance = it } }
    }
}

/** Peak resident memory of this process: VmHWM from /proc/self/status (kB x 1024), spec section 9. */
object PeakRss {
    fun read(): Long? = runCatching { parse(File("/proc/self/status").readText()) }.getOrNull()

    fun parse(status: String): Long? {
        val line = status.lineSequence().firstOrNull { it.startsWith("VmHWM:") } ?: return null
        val kb = line.removePrefix("VmHWM:").trim().removeSuffix("kB").trim().toLongOrNull() ?: return null
        return kb * 1024
    }
}

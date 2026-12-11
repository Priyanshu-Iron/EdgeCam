package com.edgecam.processing

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.edgecam.core.jobs.JobQueue
import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.jobs.MemoryInputRegistry
import com.edgecam.core.jpeg.ExifFields
import com.edgecam.pipelinejni.PipelineResult
import kotlinx.coroutines.CoroutineExceptionHandler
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
 * getExternalFilesDir(null)/jobs, recovers it once (starting [ProcessingService] if recovery left work), and runs jobs
 * one at a time with [HdrJobRunner] on a background dispatcher. Submitting a job starts the service so the work
 * continues with the app in the background. The logic lives in [ProcessingJobs]; this class adds Android.
 */
class ProcessingHub private constructor(context: Context) {
    private val app = context.applicationContext

    /**
     * Not null when getExternalFilesDir(null) was unavailable and the jobs, kept bursts and inputs live under the
     * internal files dir instead (the tools read only the external one). Logged once; the UI may show it.
     */
    val storageWarning: String?
    private val filesRoot: File

    init {
        val external = app.getExternalFilesDir(null)
        filesRoot = external ?: app.filesDir
        storageWarning = if (external == null) {
            "external storage unavailable; jobs are stored under ${app.filesDir.path}"
        } else {
            null
        }
        storageWarning?.let { Log.w(TAG, it) }
    }

    private val inputs = MemoryInputRegistry<ShotInput>()
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Log.e(TAG, "job worker failed", e) },
    )
    private val versionName: String = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName
    }.getOrNull() ?: "?"

    private val core = ProcessingJobs(
        storeDir = File(filesRoot, "jobs"),
        inputs = inputs,
        scope = scope,
        startService = ::startService,
        cleanup = InputCleanup(inputs, File(filesRoot, "bursts")),
        now = SystemClock::elapsedRealtimeNanos,
        warn = { Log.w(TAG, it) },
        inputsDir = File(filesRoot, "hdr-inputs"), // CameraViewModel's BurstStore root
    ) { checkpoint ->
        HdrJobRunner(
            pipeline = NativePipelineGateway(),
            writer = PlatformUltraHdrWriter(),
            saver = MediaStoreSaver(app.contentResolver),
            inputs = inputs,
            exifFor = ::exifFor,
            now = SystemClock::elapsedRealtimeNanos,
            peakRss = PeakRss::read,
            cacheDir = app.cacheDir,
            thermalStatus = { app.getSystemService(PowerManager::class.java)?.currentThermalStatus },
            checkpoint = checkpoint,
        )
    }

    val queue: JobQueue get() = core.queue
    val jobs: StateFlow<List<JobRecord>> get() = core.jobs

    /** Registers the input, enqueues and starts the service; the input is released if enqueueing fails. */
    fun submitMemory(input: ShotInput, record: JobRecord) = core.submitMemory(input, record)

    fun submitFolder(record: JobRecord) = core.submitFolder(record)

    fun recordShutterReady(jobId: String, ns: Long) = core.recordShutterReady(jobId, ns)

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

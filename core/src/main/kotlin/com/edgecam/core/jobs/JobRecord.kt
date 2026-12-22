package com.edgecam.core.jobs

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
enum class JobState {
    @SerialName("queued") QUEUED,
    @SerialName("running") RUNNING,
    @SerialName("done") DONE,
    @SerialName("failed") FAILED,
}

/** [kind] is "memory" or "folder". */
@Serializable data class JobInput(val kind: String, val folder: String? = null)

/** All values are SystemClock.elapsedRealtimeNanos(); null means the step did not happen (spec section 7). */
@Serializable
data class JobTimings(
    val shutterNs: Long? = null, val longFrameNs: Long? = null, val framesReadyNs: Long? = null,
    val burstWrittenNs: Long? = null, val queuedNs: Long? = null, val startedNs: Long? = null,
    val preparedNs: Long? = null, val pipelineDoneNs: Long? = null, val encodedNs: Long? = null,
    val savedNs: Long? = null, val shutterReadyNs: Long? = null,
)

@Serializable
data class JobRecord(
    val schemaVersion: Int = 1, val jobId: String, val mode: String = "hdr", val createdAtMs: Long,
    val state: JobState, val attempts: Int = 0, val cameraId: String, val input: JobInput, val hotPath: String,
    val paramsJson: String, val rotationDegrees: Int, val keepRaw: Boolean, val keepInputBurst: Boolean,
    val calibrationDir: String?, val calibration: String? = null, val fNumber: Double? = null,
    val focalLengthMm: Double? = null,
    val outputUri: String? = null, val rawUri: String? = null, val ultraHdr: Boolean? = null,
    val framesUsed: Int? = null, val longFrame: Boolean? = null, val ringFps: Double? = null,
    val peakRssBytes: Long? = null, val thermalStatus: Int? = null,
    val warnings: List<String> = emptyList(), val error: String? = null,
    val timings: JobTimings = JobTimings(), val pipelineReport: JsonElement? = null,
    val nightPlan: JsonElement? = null,
    /** Version of the tuned parameters file in [paramsJson]; null when untuned or from before M7. */
    val tunedParamsVersion: Int? = null,
)

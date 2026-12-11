package com.edgecam.pipelinejni

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * One prepared burst in native memory. The frames were copied during prepare, so the caller's buffers are free again
 * as soon as the factory returns. [run] may be called again after a refusal (the burst is kept until a run consumes
 * it). [close] releases the native job exactly once; every other method then throws IllegalStateException.
 */
class PipelineJob internal constructor(private var handle: Long) : Closeable {
    private val lock = Any()
    private var closed = false

    private inline fun <T> withHandle(block: (Long) -> T): T = synchronized(lock) {
        check(!closed) { "PipelineJob is closed" }
        block(handle)
    }

    /** [calibrationDir] null runs uncalibrated. The outcome is in [result]. */
    fun run(calibrationDir: String?, paramsJson: String, rotationDegrees: Int) =
        withHandle { NativePipeline.run(it, calibrationDir ?: "", paramsJson, rotationDegrees) }

    fun result(): PipelineResult = PipelineResult.parse(withHandle { NativePipeline.resultJson(it) })

    fun inputSummaryJson(): String = withHandle { NativePipeline.inputSummaryJson(it) }

    /** Copies the finished RGBA_8888 image into a direct buffer; false if there is none or it does not fit. */
    fun copyRgba(dst: ByteBuffer, rowBytes: Int): Boolean = withHandle { NativePipeline.copyRgba(it, dst, rowBytes) }

    /** Copies the 8-bit gain map into a direct buffer; false if there is none or it does not fit. */
    fun copyGainMap(dst: ByteBuffer, rowBytes: Int): Boolean = withHandle { NativePipeline.copyGainMap(it, dst, rowBytes) }

    /** Writes the linear DNG; null on success, else the error message. */
    fun writeLinearDng(path: String): String? = withHandle { NativePipeline.writeLinearDng(it, path) }.ifEmpty { null }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            val h = handle
            handle = 0
            NativePipeline.release(h)
        }
    }
}

object PipelineJobs {
    /**
     * Requires frames non-empty, all direct, all of equal capacity (IllegalArgumentException otherwise), checked before
     * any native call. Each buffer holds width * height little-endian uint16 values, rows without padding.
     */
    fun prepareMemory(manifestJson: String, colorJson: String, frames: List<ByteBuffer>, shutterNs: Long): PipelineJob {
        require(frames.isNotEmpty()) { "no frames" }
        frames.forEachIndexed { i, f -> require(f.isDirect) { "frame $i is not a direct ByteBuffer" } }
        val capacity = frames[0].capacity()
        frames.forEachIndexed { i, f ->
            require(f.capacity() == capacity) { "frame $i has capacity ${f.capacity()}, frame 0 has $capacity" }
        }
        return PipelineJob(NativePipeline.prepareMemory(manifestJson, colorJson, frames.toTypedArray(), shutterNs))
    }

    /** Loads a burst folder (burst.json and DNGs). Errors, like a missing folder, are in the job's [PipelineJob.result]. */
    fun prepareFolder(folder: String, shutterNs: Long): PipelineJob =
        PipelineJob(NativePipeline.prepareFolder(folder, shutterNs))
}

package com.edgecam.pipelinejni

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One prepared burst in native memory. The frames were copied during prepare, so the caller's buffers are free again
 * as soon as the factory returns. [run] may be called again after a refusal (the burst is kept until a run consumes
 * it). [close] releases the native job exactly once; every other method then throws IllegalStateException.
 *
 * Every call holds the job's lock, so [close] cannot free the job under a running [run]: it waits until the run ends
 * (seconds), and so does [result]. Do not close from the main thread while a run is in flight.
 *
 * There is no Cleaner or finalizer: a job that is never closed leaks its native memory (frames and results). Always
 * close it (`use { }`).
 *
 * Destination buffers of [copyRgba] and [copyGainMap] must be direct; their capacity is what counts, position and
 * limit are ignored and not advanced by the copy.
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

    fun result(): PipelineResult =
        withHandle { NativePipeline.resultJson(it) }?.let(PipelineResult::parse) ?: PipelineResult.OUT_OF_MEMORY

    fun inputSummaryJson(): String = withHandle { NativePipeline.inputSummaryJson(it) } ?: EMPTY_SUMMARY

    /** Copies the finished RGBA_8888 image into a direct buffer; false if there is none or it does not fit. */
    fun copyRgba(dst: ByteBuffer, rowBytes: Int): Boolean = withHandle { NativePipeline.copyRgba(it, dst, rowBytes) }

    /** Copies the 8-bit gain map into a direct buffer; false if there is none or it does not fit. */
    fun copyGainMap(dst: ByteBuffer, rowBytes: Int): Boolean = withHandle { NativePipeline.copyGainMap(it, dst, rowBytes) }

    /** Writes the linear DNG; null on success, else the error message. */
    fun writeLinearDng(path: String): String? =
        (withHandle { NativePipeline.writeLinearDng(it, path) } ?: "out of memory").ifEmpty { null }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            val h = handle
            handle = 0
            NativePipeline.release(h)
        }
    }

    private companion object {
        // What the native side reports for a job that does not exist.
        const val EMPTY_SUMMARY =
            """{"frames": 0, "longFrames": 0, "width": 0, "height": 0, "cfa": null, "color": null}"""
    }
}

/** Factories for [PipelineJob]. Both load the library first ([NativePipeline.load] with no path) if it is not loaded. */
object PipelineJobs {
    /**
     * Requires frames non-empty, all direct, all little-endian ([ByteBuffer.order]) and all of equal capacity
     * (IllegalArgumentException otherwise), checked before any native call. Each buffer holds width * height
     * little-endian uint16 values, rows without padding; position and limit are ignored. The order flag does not change
     * the bytes native code reads, but a big-endian buffer written with putShort holds byte-swapped samples, so it is
     * refused.
     */
    fun prepareMemory(manifestJson: String, colorJson: String, frames: List<ByteBuffer>, shutterNs: Long): PipelineJob {
        require(frames.isNotEmpty()) { "no frames" }
        frames.forEachIndexed { i, f ->
            require(f.isDirect) { "frame $i is not a direct ByteBuffer" }
            require(f.order() == ByteOrder.LITTLE_ENDIAN) { "frame $i is not little-endian" }
        }
        val capacity = frames[0].capacity()
        frames.forEachIndexed { i, f ->
            require(f.capacity() == capacity) { "frame $i has capacity ${f.capacity()}, frame 0 has $capacity" }
        }
        NativePipeline.load()
        return PipelineJob(NativePipeline.prepareMemory(manifestJson, colorJson, frames.toTypedArray(), shutterNs))
    }

    /** Loads a burst folder (burst.json and DNGs). Errors, like a missing folder, are in the job's [PipelineJob.result]. */
    fun prepareFolder(folder: String, shutterNs: Long): PipelineJob {
        NativePipeline.load()
        return PipelineJob(NativePipeline.prepareFolder(folder, shutterNs))
    }
}

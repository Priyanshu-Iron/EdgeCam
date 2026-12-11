package com.edgecam.processing

import com.edgecam.pipelinejni.PipelineJob
import com.edgecam.pipelinejni.PipelineJobs
import com.edgecam.pipelinejni.PipelineResult
import java.io.Closeable
import java.nio.ByteBuffer

/** The pipeline as the job runner sees it; [NativePipelineGateway] on the phone, fakes in JVM tests. */
interface PipelineGateway {
    /** Copies the frames into native memory; [input]'s buffers are free again when this returns. */
    fun prepareMemory(input: ShotInput): PreparedJob

    fun prepareFolder(folder: String, shutterNs: Long): PreparedJob
}

/** One prepared burst. A refused [run] keeps the burst, so [run] may be called again (ruling P1, D20). */
interface PreparedJob : Closeable {
    /** [calibrationDir] null runs uncalibrated. Returns the job's result after the run. */
    fun run(calibrationDir: String?, paramsJson: String, rotationDegrees: Int): PipelineResult
    fun copyRgba(dst: ByteBuffer, rowBytes: Int): Boolean
    fun copyGainMap(dst: ByteBuffer, rowBytes: Int): Boolean
    /** null on success, else the error message. */
    fun writeLinearDng(path: String): String?
}

class NativePipelineGateway : PipelineGateway {
    override fun prepareMemory(input: ShotInput): PreparedJob =
        NativePreparedJob(PipelineJobs.prepareMemory(input.manifestJson, input.colorJson, input.frames, input.shutterNs))

    override fun prepareFolder(folder: String, shutterNs: Long): PreparedJob =
        NativePreparedJob(PipelineJobs.prepareFolder(folder, shutterNs))

    private class NativePreparedJob(private val job: PipelineJob) : PreparedJob {
        override fun run(calibrationDir: String?, paramsJson: String, rotationDegrees: Int): PipelineResult {
            job.run(calibrationDir, paramsJson, rotationDegrees)
            return job.result()
        }

        override fun copyRgba(dst: ByteBuffer, rowBytes: Int) = job.copyRgba(dst, rowBytes)
        override fun copyGainMap(dst: ByteBuffer, rowBytes: Int) = job.copyGainMap(dst, rowBytes)
        override fun writeLinearDng(path: String) = job.writeLinearDng(path)
        override fun close() = job.close()
    }
}

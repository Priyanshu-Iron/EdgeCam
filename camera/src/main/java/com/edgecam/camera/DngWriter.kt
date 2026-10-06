package com.edgecam.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.util.Size
import com.edgecam.core.stats.RawFrame
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object DngWriter {
    /** Direct buffer reused across frames: DngCreator needs a ByteBuffer and a RawFrame only exposes its ShortBuffer view. */
    private var scratch: ByteBuffer? = null

    /**
     * Writes [frame] as a DNG with the metadata of [characteristics] and [result]. No thumbnail is set.
     * DngCreator.writeByteBuffer ignores the buffer's position (it reads from index 0 plus the offset) and reads
     * 16-bit samples in the platform's native byte order, so the samples are copied into a native-order buffer from 0.
     */
    @Synchronized
    fun write(out: File, characteristics: CameraCharacteristics, result: TotalCaptureResult, frame: RawFrame) {
        val pixels = frame.width * frame.height
        require(frame.samples.remaining() >= pixels) {
            "frame has ${frame.samples.remaining()} samples, needs $pixels"
        }
        val buffer = scratch?.takeIf { it.capacity() >= pixels * 2 }
            ?: ByteBuffer.allocateDirect(pixels * 2).also { scratch = it }
        buffer.clear()
        buffer.order(ByteOrder.nativeOrder())
        val source = frame.samples.duplicate()
        source.limit(source.position() + pixels)
        buffer.asShortBuffer().put(source)
        DngCreator(characteristics, result).use { creator ->
            out.outputStream().buffered(OUTPUT_BUFFER_BYTES).use { stream ->
                creator.writeByteBuffer(stream, Size(frame.width, frame.height), buffer, 0)
            }
        }
    }

    /** Drops the scratch buffer; the next [write] allocates a new one. */
    @Synchronized
    internal fun releaseScratch() {
        scratch = null
    }

    private const val OUTPUT_BUFFER_BYTES = 1 shl 16
}

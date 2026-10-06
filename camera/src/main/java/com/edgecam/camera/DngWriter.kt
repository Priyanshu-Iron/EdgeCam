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
    /**
     * Writes [frame] as a DNG with the metadata of [characteristics] and [result]. No thumbnail is set.
     * A RawFrame only exposes a ShortBuffer view, so the samples are copied into a new native-order direct buffer;
     * burst capture avoids that copy by handing its pooled buffer to [writePixels].
     */
    fun write(out: File, characteristics: CameraCharacteristics, result: TotalCaptureResult, frame: RawFrame) {
        val pixels = frame.width * frame.height
        require(frame.samples.remaining() >= pixels) {
            "frame has ${frame.samples.remaining()} samples, needs $pixels"
        }
        val buffer = ByteBuffer.allocateDirect(pixels * 2).order(ByteOrder.nativeOrder())
        val source = frame.samples.duplicate()
        source.limit(source.position() + pixels)
        buffer.asShortBuffer().put(source)
        writePixels(out, characteristics, result, Size(frame.width, frame.height), buffer)
    }

    /**
     * Writes [pixels] (16-bit samples in native byte order, row-major without padding, starting at index 0) as a DNG.
     * DngCreator.writeByteBuffer ignores the buffer's position and limit: it reads from index 0 plus the offset.
     */
    internal fun writePixels(out: File, characteristics: CameraCharacteristics, result: TotalCaptureResult, size: Size, pixels: ByteBuffer) {
        require(pixels.capacity() >= size.width * size.height * 2) {
            "buffer holds ${pixels.capacity()} bytes, needs ${size.width * size.height * 2}"
        }
        DngCreator(characteristics, result).use { creator ->
            out.outputStream().buffered(OUTPUT_BUFFER_BYTES).use { stream ->
                creator.writeByteBuffer(stream, size, pixels, 0)
            }
        }
    }

    private const val OUTPUT_BUFFER_BYTES = 1 shl 16
}

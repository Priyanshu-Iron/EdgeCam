package com.edgecam.processing

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * An in-memory job input: the burst manifest and colour JSON plus the pooled frame buffers (direct, little-endian,
 * width * height * 2 bytes each, whole buffers, not slices). [release] hands the buffers back (for a camera Shot,
 * Shot.release); the runner calls it once, right after the pipeline's prepare has copied the frames and before run.
 * It is idempotent.
 */
class ShotInput(
    val manifestJson: String,
    val colorJson: String,
    val frames: List<ByteBuffer>,
    val shutterNs: Long,
    private val releaseFrames: () -> Unit,
) {
    private val released = AtomicBoolean(false)

    val isReleased: Boolean get() = released.get()

    fun release() {
        if (released.compareAndSet(false, true)) releaseFrames()
    }
}

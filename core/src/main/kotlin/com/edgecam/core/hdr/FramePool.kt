package com.edgecam.core.hdr

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.IdentityHashMap

/**
 * Fixed set of frame buffers. Thread-safe; buffers are tracked by identity (ByteBuffer.equals compares content).
 */
class FramePool(
    val capacity: Int,
    val bufferBytes: Int,
    allocate: (Int) -> ByteBuffer = { ByteBuffer.allocateDirect(it) },
) {
    private val lock = Any()
    private val freeList = ArrayDeque<ByteBuffer>()
    // value true = currently free
    private val state = IdentityHashMap<ByteBuffer, Boolean>()

    init {
        repeat(capacity) {
            val b = allocate(bufferBytes).order(ByteOrder.LITTLE_ENDIAN)
            freeList.addLast(b)
            state[b] = true
        }
    }

    val free: Int get() = synchronized(lock) { freeList.size }

    /** A cleared little-endian buffer, or null when none is free. */
    fun acquire(): ByteBuffer? = synchronized(lock) {
        val b = freeList.removeFirstOrNull() ?: return null
        state[b] = false
        b.clear()
        b.order(ByteOrder.LITTLE_ENDIAN)
        b
    }

    fun release(buffer: ByteBuffer) = synchronized(lock) {
        val isFree = state[buffer] ?: throw IllegalArgumentException("buffer does not belong to this pool")
        require(!isFree) { "buffer is already free" }
        state[buffer] = true
        freeList.addLast(buffer)
    }
}

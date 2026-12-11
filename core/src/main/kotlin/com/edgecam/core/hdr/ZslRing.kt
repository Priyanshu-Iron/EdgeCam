package com.edgecam.core.hdr

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** A frame taken out of the ring for a shot. Its buffer returns to the pool on the first [release]. */
class DetachedFrame<T>(
    val buffer: ByteBuffer,
    val entry: RingEntry,
    val payload: T,
    private val pool: FramePool,
) {
    private val released = AtomicBoolean(false)

    fun release() {
        if (released.compareAndSet(false, true)) pool.release(buffer)
    }
}

/**
 * The newest [capacity] frames, ascending by timestamp. Thread-safe (one lock; lock order ring then pool, the pool never
 * calls back). Every buffer is always in exactly one place: the pool, the caller (from [bufferForNext] / [detach]), or a ring entry.
 */
class ZslRing<T>(val capacity: Int, private val pool: FramePool) {
    private class Slot<T>(val buffer: ByteBuffer, val entry: RingEntry, val payload: T)

    private val lock = Any()
    private val slots = ArrayList<Slot<T>>()

    /** From the pool, else the oldest ring entry's buffer (that entry is dropped). Null only if both are empty. */
    fun bufferForNext(): ByteBuffer? = synchronized(lock) {
        pool.acquire() ?: run {
            if (slots.isEmpty()) return null
            val b = slots.removeAt(0).buffer
            b.clear()
            b.order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b
        }
    }

    fun commit(buffer: ByteBuffer, entry: RingEntry, payload: T) = synchronized(lock) {
        var i = slots.size
        while (i > 0 && slots[i - 1].entry.timestampNs > entry.timestampNs) i--
        slots.add(i, Slot(buffer, entry, payload))
        while (slots.size > capacity) pool.release(slots.removeAt(0).buffer)
    }

    /** A buffer from [bufferForNext] that will not be committed goes back to the pool. */
    fun abandon(buffer: ByteBuffer) = pool.release(buffer)

    fun entries(): List<RingEntry> = synchronized(lock) { slots.map { it.entry } }

    /**
     * Removes the frames with these timestamps from the ring and returns them in the given order. All-or-nothing:
     * an unknown timestamp throws IllegalArgumentException and leaves the ring unchanged.
     */
    fun detach(timestampsNs: List<Long>): List<DetachedFrame<T>> = synchronized(lock) {
        val picked = timestampsNs.map { ts ->
            slots.firstOrNull { it.entry.timestampNs == ts } ?: throw IllegalArgumentException("no ring entry at $ts")
        }
        require(picked.toSet().size == picked.size) { "duplicate timestamps" }
        slots.removeAll(picked.toSet())
        picked.map { DetachedFrame(it.buffer, it.entry, it.payload, pool) }
    }

    fun canShoot(shotFrames: Int): Boolean = pool.free >= shotFrames
}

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
    // Buffers handed out by bufferForNext and not yet committed or abandoned.
    private val outstanding = java.util.IdentityHashMap<ByteBuffer, Boolean>()

    /** From the pool, else the oldest ring entry's buffer (that entry is dropped). Null only if both are empty. */
    fun bufferForNext(): ByteBuffer? = synchronized(lock) {
        val b = pool.acquire() ?: run {
            if (slots.isEmpty()) return null
            val old = slots.removeAt(0).buffer
            old.clear()
            old.order(java.nio.ByteOrder.LITTLE_ENDIAN)
            old
        }
        outstanding[b] = true
        b
    }

    /** [buffer] must come from [bufferForNext] and not yet be committed or abandoned, else IllegalArgumentException. */
    fun commit(buffer: ByteBuffer, entry: RingEntry, payload: T) = synchronized(lock) {
        require(outstanding.remove(buffer) != null) { "buffer was not handed out by bufferForNext (or already committed/abandoned)" }
        var i = slots.size
        while (i > 0 && slots[i - 1].entry.timestampNs > entry.timestampNs) i--
        slots.add(i, Slot(buffer, entry, payload))
        while (slots.size > capacity) pool.release(slots.removeAt(0).buffer)
    }

    /** A buffer from [bufferForNext] that will not be committed goes back to the pool. */
    fun abandon(buffer: ByteBuffer) = synchronized(lock) {
        require(outstanding.remove(buffer) != null) { "buffer was not handed out by bufferForNext (or already committed/abandoned)" }
        pool.release(buffer)
    }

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

    /** Result of [selectAndDetach]: the selection and the frames now owned by the caller (release each exactly once). */
    class Shot<T>(val selection: Selection, val frames: List<DetachedFrame<T>>)

    /**
     * Selects and detaches in one critical section, so no commit can evict a selected frame in between.
     * Ready: all selected frames, ascending. Wait: the frames in `have` are detached now (the caller then waits for
     * post-shutter frames, which it detaches with [detach] as they commit). Empty: nothing detached.
     */
    fun selectAndDetach(shutterNs: Long, frames: Int, minFrames: Int = 3): Shot<T> = synchronized(lock) {
        val sel = ZslSelector.select(slots.map { it.entry }, shutterNs, frames, minFrames)
        val stamps = when (sel) {
            is Selection.Ready -> sel.timestampsNs
            is Selection.Wait -> sel.have
            Selection.Empty -> emptyList()
        }
        Shot(sel, detach(stamps))
    }

    /** [ZslSelector.target] on the ring now: the exposure a shot at [shutterNs] would select, or null. */
    fun target(shutterNs: Long): RingEntry? = synchronized(lock) { ZslSelector.target(slots.map { it.entry }, shutterNs) }

    /**
     * A pending preview image either replaces a ring slot or returns to the pool. Count only
     * buffers beyond the ring capacity as temporary overlap. Detached shots never get credit.
     * Keep a free buffer for the long exposure and require complete frames before opening.
     */
    fun canShoot(shotFrames: Int, minFrames: Int = 0): Boolean = synchronized(lock) {
        val free = pool.free
        val overlap = (slots.size + outstanding.size - capacity).coerceAtLeast(0)
        free > 0 && free + overlap >= shotFrames && slots.count { it.entry.complete } >= minFrames
    }
}

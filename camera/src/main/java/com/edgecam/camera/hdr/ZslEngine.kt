package com.edgecam.camera.hdr

import com.edgecam.camera.CameraFailure
import com.edgecam.core.FramePairing
import com.edgecam.core.hdr.DetachedFrame
import com.edgecam.core.hdr.RingEntry
import com.edgecam.core.hdr.Selection
import com.edgecam.core.hdr.ZslRing
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Camera2-free core of the ZSL camera (spec 6.2): pairs RAW images with capture results by sensor timestamp,
 * commits them to [ring], and collects a shot's frames.
 *
 * Buffer rule: every buffer from [ZslRing.bufferForNext] is committed or abandoned exactly once, on every path
 * (copy or describe failure, a capture failure, an orphaned image, a repeated timestamp, [close]). Long frames are
 * committed and detached in one critical section, so they never stay in the ring; a long frame no shot is waiting for
 * is released.
 *
 * Orphans: results arrive in frame order, so a waiting image whose result has not come is abandoned once it is older
 * than the newest paired frame by more than 2 x [frameDurationNs] (the current plan's), or older than the
 * [maxPendingImages] most recent results; and at most [maxPendingImages] images wait. A failed capture's image is
 * abandoned whether it is already waiting or arrives later.
 *
 * [onImage], [onResult] and [onFailed] are called on the camera thread; [collect] from a coroutine.
 * [describe] runs on the camera thread outside the engine's lock, before the commit (metering goes there).
 */
class ZslEngine<R, P>(
    private val ring: ZslRing<P>,
    private val describe: (timestampNs: Long, result: R, buffer: ByteBuffer) -> Described<P>,
    private val clockNs: () -> Long,
    private val frameDurationNs: () -> Long,
    private val maxPendingImages: Int = 4,
    private val maxPendingResults: Int = 8,
    private val onTagged: ((Long, DetachedFrame<P>) -> Boolean)? = null,
    private val onChange: () -> Unit = {},
) {
    /** What a paired frame becomes: its ring entry, payload, and the long request it answers (null for ring frames). */
    class Described<P>(val entry: RingEntry, val payload: P, val longId: Long?)

    /** A shot's frames, owned by the caller: release each exactly once. [base] is ascending by timestamp. */
    class Collected<P>(
        val base: List<DetachedFrame<P>>,
        val long: DetachedFrame<P>?,
        val longArrivedNs: Long?,
        val warnings: List<String>,
    ) {
        fun release() {
            base.forEach { it.release() }
            long?.release()
        }

        /**
         * The shot's frames ascending by sensor timestamp, the long frame where it falls (final review I2): a base frame
         * taken in the Wait path can come after the long frame, and the in-memory manifest must be strictly ascending.
         * [keepLong] false leaves the long frame out (the caller releases it).
         */
        fun ordered(keepLong: Boolean = true): List<DetachedFrame<P>> =
            (base + listOfNotNull(long?.takeIf { keepLong })).sortedBy { it.entry.timestampNs }
    }

    private class ShotState<P>(
        val shutterNs: Long,
        val exposureNs: Long,
        val iso: Int,
        val minFrames: Int,
        val longId: Long?,
        var acceptingBase: Boolean,
    ) {
        val base = ArrayList<DetachedFrame<P>>()
        var acceptingLong = longId != null
        var long: DetachedFrame<P>? = null
        var longArrivedNs: Long? = null

        fun matches(e: RingEntry) = e.complete && e.timestampNs > shutterNs &&
            abs(e.iso - iso) <= TOLERANCE * iso && abs(e.exposureNs - exposureNs) <= TOLERANCE * exposureNs
    }

    private val lock = Any()
    private val pendingImages = ArrayList<Pair<Long, ByteBuffer>>()
    private val pendingResults = ArrayList<Pair<Long, R>>()
    private val recentResults = ArrayDeque<Long>()
    private val failedStamps = LinkedHashSet<Long>()
    private var newestPairedNs = Long.MIN_VALUE
    private val recentBase = ArrayDeque<Long>()
    private var shot: ShotState<P>? = null
    private var closed = false
    private val version = MutableStateFlow(0L)

    /**
     * Copies one image into a ring buffer ([copy] fills it). False if the image was dropped (no buffer, closed, or its
     * capture already failed).
     */
    fun onImage(timestampNs: Long, copy: (ByteBuffer) -> Unit): Boolean {
        val buffer = synchronized(lock) {
            if (closed || failedStamps.remove(timestampNs)) null else ring.bufferForNext()
        } ?: return false
        try {
            copy(buffer)
        } catch (t: Throwable) {
            ring.abandon(buffer)
            throw t
        }
        val paired = synchronized(lock) {
            if (closed || failedStamps.remove(timestampNs)) {
                ring.abandon(buffer)
                return false
            }
            pendingImages += timestampNs to buffer
            takePairs().also { ageOut() }
        }
        finishAll(paired)
        return true
    }

    fun onResult(timestampNs: Long, result: R) {
        val paired = synchronized(lock) {
            if (closed) return
            pendingResults += timestampNs to result
            recentResults.addLast(timestampNs)
            while (recentResults.size > maxPendingImages) recentResults.removeFirst()
            val pairs = takePairs()
            while (pendingResults.size > maxPendingResults) pendingResults.removeAt(0)
            ageOut()
            pairs
        }
        finishAll(paired)
    }

    /** The capture at [timestampNs] failed: its image is abandoned, now if it is waiting, else when it arrives. */
    fun onFailed(timestampNs: Long) {
        synchronized(lock) {
            val i = pendingImages.indexOfFirst { it.first == timestampNs }
            if (i >= 0) {
                ring.abandon(pendingImages.removeAt(i).second)
            } else {
                failedStamps += timestampNs
                while (failedStamps.size > FAILED_KEPT) failedStamps.remove(failedStamps.first())
            }
            pendingResults.removeAll { it.first == timestampNs }
        }
        changed()
    }

    private class Pair3<R>(val ts: Long, val buffer: ByteBuffer, val result: R)

    /**
     * Under the lock: removes and returns the complete image/result pairs (FramePairing: the first image or result of a
     * timestamp wins), ascending. A second image with the same timestamp is abandoned.
     */
    private fun takePairs(): List<Pair3<R>> {
        val complete = FramePairing.pair(pendingImages, pendingResults).filter { it.complete }
        if (complete.isEmpty()) return emptyList()
        val stamps = complete.map { it.timestampNs }.toSet()
        val seen = HashSet<Long>()
        val it = pendingImages.iterator()
        while (it.hasNext()) {
            val (ts, buffer) = it.next()
            if (ts !in stamps) continue
            it.remove()
            if (!seen.add(ts)) ring.abandon(buffer) // FramePairing kept the first one
        }
        pendingResults.removeAll { it.first in stamps }
        newestPairedNs = maxOf(newestPairedNs, complete.last().timestampNs)
        return complete.map { Pair3(it.timestampNs, it.frame!!, it.result!!) }
    }

    /** Under the lock: abandons orphaned images (see the class comment). */
    private fun ageOut() {
        val window = 2 * frameDurationNs()
        val byTime = if (newestPairedNs == Long.MIN_VALUE) Long.MIN_VALUE else newestPairedNs - window
        val byCount = if (recentResults.size >= maxPendingImages) recentResults.min() else Long.MIN_VALUE
        val it = pendingImages.iterator()
        while (it.hasNext()) {
            val (ts, buffer) = it.next()
            if (ts < byTime || ts < byCount) {
                it.remove()
                ring.abandon(buffer)
            }
        }
        while (pendingImages.size > maxPendingImages) ring.abandon(pendingImages.removeAt(0).second)
    }

    /** Finishes every pair even if one fails; the first failure is rethrown afterwards. */
    private fun finishAll(pairs: List<Pair3<R>>) {
        var failure: Throwable? = null
        for (p in pairs) {
            try {
                finish(p)
            } catch (t: Throwable) {
                if (failure == null) failure = t
            }
        }
        failure?.let { throw it }
    }

    private fun finish(p: Pair3<R>) {
        val d = try {
            describe(p.ts, p.result, p.buffer)
        } catch (t: Throwable) {
            ring.abandon(p.buffer)
            throw t
        }
        var unwanted: DetachedFrame<P>? = null
        synchronized(lock) {
            if (closed || ring.entries().any { it.timestampNs == p.ts }) {
                ring.abandon(p.buffer)
                return
            }
            ring.commit(p.buffer, d.entry, d.payload)
            val inRing = ring.entries().any { it.timestampNs == p.ts }
            val s = shot
            if (d.longId != null) {
                if (inRing) {
                    val f = ring.detach(listOf(p.ts)).single()
                    if (s != null && s.acceptingLong && s.long == null && s.longId == d.longId) {
                        s.long = f
                        s.longArrivedNs = clockNs()
                    } else {
                        unwanted = f
                    }
                }
            } else {
                recentBase.addLast(p.ts)
                while (recentBase.size > RATE_FRAMES + 1) recentBase.removeFirst()
                if (inRing && s != null && s.acceptingBase && s.base.size < s.minFrames && s.matches(d.entry)) {
                    s.base += ring.detach(listOf(p.ts)).single()
                }
            }
        }
        unwanted?.let { frame ->
            if (onTagged?.invoke(requireNotNull(d.longId), frame) != true) frame.release()
        }
        changed()
    }

    /**
     * Spec 6.2 steps 2 to 4. Ready: the frames come back detached. Wait: the `have` frames are detached at once, then
     * post-shutter matching frames are taken as they commit until there are [minFrames] or [baseWaitMs] passes.
     * With [longId], the long frame tagged with it is awaited until [longWaitMs] after the call; if it does not come
     * the shot carries the warning "long frame did not arrive". Empty selection: CameraFailure("no frames").
     */
    suspend fun collect(
        shutterNs: Long,
        frames: Int,
        longId: Long?,
        minFrames: Int = 3,
        baseWaitMs: Long = 1_000,
        longWaitMs: Long = 1_500,
    ): Collected<P> {
        val startNs = clockNs()
        val state = synchronized(lock) {
            if (closed) throw CameraFailure(null, "camera closed")
            check(shot == null) { "a shot is already in progress" }
            val res = ring.selectAndDetach(shutterNs, frames, minFrames)
            val s = when (val sel = res.selection) {
                Selection.Empty -> throw CameraFailure(null, "no frames")
                is Selection.Ready -> {
                    val newest = res.frames.last().entry
                    ShotState<P>(shutterNs, newest.exposureNs, newest.iso, minFrames, longId, acceptingBase = false)
                }
                is Selection.Wait -> ShotState(shutterNs, sel.exposureNs, sel.iso, minFrames, longId, acceptingBase = true)
            }
            s.base += res.frames
            shot = s
            s
        }
        changed()
        try {
            withTimeoutOrNull(baseWaitMs) {
                version.first { synchronized(lock) { closed || state.base.size >= minFrames } }
            }
            synchronized(lock) {
                state.acceptingBase = false
                if (closed) throw CameraFailure(null, "camera closed")
            }
            if (longId != null) {
                val leftMs = longWaitMs - (clockNs() - startNs) / 1_000_000
                if (leftMs > 0) withTimeoutOrNull(leftMs) {
                    version.first { synchronized(lock) { closed || state.long != null } }
                }
            }
            synchronized(lock) {
                state.acceptingLong = false
                shot = null
                if (closed) throw CameraFailure(null, "camera closed")
            }
            if (state.base.isEmpty()) throw CameraFailure(null, "no frames")
            val warnings = if (longId != null && state.long == null) listOf(LONG_MISSING) else emptyList()
            return Collected(state.base.sortedBy { it.entry.timestampNs }, state.long, state.longArrivedNs, warnings)
        } catch (t: Throwable) {
            synchronized(lock) {
                state.acceptingBase = false
                state.acceptingLong = false
                if (shot === state) shot = null
            }
            state.base.forEach { it.release() }
            state.long?.release()
            changed()
            throw t
        }
    }

    /** Frames per second from the median interval between the last 30 ring (non-long) frames; 0 with fewer than 2. */
    fun ringFps(): Double {
        val stamps = synchronized(lock) { recentBase.toList() }
        if (stamps.size < 2) return 0.0
        val intervals = stamps.zipWithNext { a, b -> b - a }.sorted()
        val n = intervals.size
        val median = if (n % 2 == 1) intervals[n / 2].toDouble() else (intervals[n / 2 - 1] + intervals[n / 2]) / 2.0
        return if (median > 0) 1e9 / median else 0.0
    }

    fun ringSize(): Int = ring.entries().size

    /**
     * The pool covers [shotFrames] after pending preview replacements and the ring holds at least [minRingFrames] complete frames; right after
     * open the ring is empty and a press would fail with "no frames", so the shutter is not Ready yet.
     */
    fun canShoot(shotFrames: Int, minRingFrames: Int = MIN_READY_FRAMES): Boolean = ring.canShoot(shotFrames, minRingFrames)

    /** The ring frame whose exposure a shot at [shutterNs] would select (ZslSelector's target), or null. */
    fun target(shutterNs: Long): RingEntry? = ring.target(shutterNs)

    /**
     * Abandons waiting images, returns every ring buffer to the pool and fails a shot in progress (which releases its
     * frames). Frames already handed out in a [Collected] stay with their owner. Later images are dropped.
     */
    fun close() {
        val drained = synchronized(lock) {
            if (closed) return
            closed = true
            pendingImages.forEach { ring.abandon(it.second) }
            pendingImages.clear()
            pendingResults.clear()
            ring.detach(ring.entries().map { it.timestampNs })
        }
        drained.forEach { it.release() }
        changed()
    }

    private fun changed() {
        version.update { it + 1 }
        onChange()
    }

    companion object {
        const val LONG_MISSING = "long frame did not arrive"

        /** Ring frames needed before the shutter is Ready (the selector's minimum for a Ready selection). */
        const val MIN_READY_FRAMES = 3
        private const val TOLERANCE = 0.01
        private const val RATE_FRAMES = 30
        private const val FAILED_KEPT = 16
    }
}

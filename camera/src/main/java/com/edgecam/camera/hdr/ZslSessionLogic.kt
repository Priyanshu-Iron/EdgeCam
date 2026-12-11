package com.edgecam.camera.hdr

import com.edgecam.camera.CameraFailure
import com.edgecam.core.hdr.HdrPlan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Frame number to sensor timestamp, for the callbacks that carry only a frame number (capture failures, results
 * without SENSOR_TIMESTAMP). Each method returns the timestamp whose image the engine must abandon, or null.
 * Camera thread only. Keeps the last [keep] frames.
 */
internal class CaptureTimestamps(private val keep: Int = 64) {
    private val started = object : LinkedHashMap<Long, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Long>?) = size > keep
    }
    private val failedBeforeStart = LinkedHashSet<Long>()

    /** onCaptureStarted. If this frame already failed, its timestamp is returned now. */
    fun started(frameNumber: Long, timestampNs: Long): Long? {
        started[frameNumber] = timestampNs
        return if (failedBeforeStart.remove(frameNumber)) timestampNs else null
    }

    /** onCaptureFailed: the timestamp if known; otherwise the frame number is remembered until [started]. */
    fun failed(frameNumber: Long): Long? {
        started[frameNumber]?.let { return it }
        failedBeforeStart += frameNumber
        while (failedBeforeStart.size > keep) failedBeforeStart.remove(failedBeforeStart.first())
        return null
    }

    /** A result without SENSOR_TIMESTAMP: the timestamp of the same frame number if known, else null (aging handles it). */
    fun resultWithoutTimestamp(frameNumber: Long): Long? = started[frameNumber]
}

/**
 * Keeps the repeating request on the newest plan. Every submission runs through [post] (the camera handler, FIFO) and
 * reads [plan] when it runs, so a focus tap queued before a metering change still ends on the newest plan.
 * [submit] sends a request built from (plan, AF region); `trigger` = true is the one-shot AF trigger.
 */
internal class RepeatingUpdater<Region : Any>(
    private val plan: () -> HdrPlan,
    private val post: (() -> Unit) -> Unit,
    private val submit: (plan: HdrPlan, region: Region?, trigger: Boolean) -> Unit,
) {
    private var region: Region? = null // touched only by posted tasks

    /** Replaces the repeating request with one built from the current plan. */
    fun refresh() = post { submit(plan(), region, false) }

    /** Sets the AF region, replaces the repeating request and sends one AF trigger, all from the plan at run time. */
    fun focus(newRegion: Region) = post {
        region = newRegion
        val p = plan()
        submit(p, newRegion, false)
        submit(p, newRegion, true)
    }
}

/**
 * The waits of [ZslSession.open] (final review T11): every await is bounded by a timeout and is released with
 * "camera closed" by [closeAll], so an open never hangs (while the caller holds its lock) on a camera thread that a
 * close or a fatal error has quit. A wait started after [closeAll] fails at once.
 */
internal class OpenWaits {
    private val lock = Any()
    private var closed = false
    private val pending = ArrayList<CompletableDeferred<*>>()

    /** Awaits [d] up to [timeoutMs]; throws CameraFailure([timeoutMessage]) on timeout, "camera closed" after [closeAll]. */
    suspend fun <T> await(d: CompletableDeferred<T>, timeoutMs: Long, timeoutMessage: String): T {
        synchronized(lock) {
            if (closed) throw CameraFailure(null, CLOSED)
            pending += d
        }
        try {
            return withTimeoutOrNull(timeoutMs) { d.await() } ?: throw CameraFailure(null, timeoutMessage)
        } finally {
            synchronized(lock) { pending.remove(d) }
        }
    }

    /**
     * Runs [block] on the camera thread through [post] and awaits it. [post] returning false (the looper is quitting)
     * throws CameraFailure("camera closed") at once instead of waiting for a task that will never run.
     */
    suspend fun runPosted(post: (Runnable) -> Boolean, timeoutMs: Long, timeoutMessage: String, block: () -> Unit) {
        val done = CompletableDeferred<Unit>()
        val posted = post(Runnable {
            try {
                block()
                done.complete(Unit)
            } catch (t: Throwable) {
                done.completeExceptionally(t)
            }
        })
        if (!posted) throw CameraFailure(null, CLOSED)
        await(done, timeoutMs, timeoutMessage)
    }

    fun closeAll() {
        val waiting = synchronized(lock) {
            closed = true
            pending.toList().also { pending.clear() }
        }
        waiting.forEach { it.completeExceptionally(CameraFailure(null, CLOSED)) }
    }

    companion object {
        const val CLOSED = "camera closed"
    }
}

package com.edgecam.camera.hdr

import com.edgecam.core.hdr.HdrPlan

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

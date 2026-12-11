package com.edgecam.core.hdr

/** One frame in the ZSL ring: its sensor timestamp, the exposure it was captured with, and whether it is fully received. */
data class RingEntry(val timestampNs: Long, val exposureNs: Long, val iso: Int, val complete: Boolean)

sealed interface Selection {
    /** Enough matching frames; timestamps ascending. */
    data class Ready(val timestampsNs: List<Long>) : Selection

    /** Fewer than the minimum matched; [needed] more frames with [exposureNs] and [iso] are wanted from after the press. */
    data class Wait(val have: List<Long>, val needed: Int, val exposureNs: Long, val iso: Int) : Selection

    data object Empty : Selection
}

object ZslSelector {
    private const val EXPOSURE_TOLERANCE = 0.01

    /**
     * Target = newest complete entry with timestamp <= shutterNs. Matches: complete, ISO and exposure within 1% of the
     * target's, timestamp <= shutterNs; newest first, up to [frames]. At least [minFrames] -> Ready; 1 until [minFrames]
     * -> Wait(needed = minFrames - count); none -> Empty.
     */
    /** The entry [select] would match against: the newest complete entry at or before [shutterNs], or null. */
    fun target(ring: List<RingEntry>, shutterNs: Long): RingEntry? =
        ring.filter { it.complete && it.timestampNs <= shutterNs }.maxByOrNull { it.timestampNs }

    fun select(ring: List<RingEntry>, shutterNs: Long, frames: Int, minFrames: Int = 3): Selection {
        require(frames >= 1 && minFrames in 1..frames) { "need frames >= 1 and minFrames in 1..frames" }
        val eligible = ring.filter { it.complete && it.timestampNs <= shutterNs }.sortedByDescending { it.timestampNs }
        val target = eligible.firstOrNull() ?: return Selection.Empty
        val matches = eligible
            .filter {
                Math.abs(it.iso - target.iso) <= EXPOSURE_TOLERANCE * target.iso &&
                    Math.abs(it.exposureNs - target.exposureNs) <= EXPOSURE_TOLERANCE * target.exposureNs
            }
            .take(frames)
            .map { it.timestampNs }
            .reversed()
        return if (matches.size >= minFrames) Selection.Ready(matches)
        else Selection.Wait(matches, minFrames - matches.size, target.exposureNs, target.iso)
    }
}

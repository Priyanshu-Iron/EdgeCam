package com.edgecam.core

data class PairedFrame<F, R>(val timestampNs: Long, val frame: F?, val result: R?) {
    val complete: Boolean get() = frame != null && result != null
}

object FramePairing {
    /** One entry per distinct timestamp, sorted ascending. For a repeated timestamp the first occurrence wins. */
    fun <F, R> pair(frames: List<Pair<Long, F>>, results: List<Pair<Long, R>>): List<PairedFrame<F, R>> {
        val frameByTs = HashMap<Long, F>()
        for ((ts, frame) in frames) frameByTs.putIfAbsent(ts, frame)
        val resultByTs = HashMap<Long, R>()
        for ((ts, result) in results) resultByTs.putIfAbsent(ts, result)
        return (frameByTs.keys + resultByTs.keys).sorted()
            .map { ts -> PairedFrame(ts, frameByTs[ts], resultByTs[ts]) }
    }
}

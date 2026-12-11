package com.edgecam.core.jobs

import java.util.concurrent.ConcurrentHashMap

/** Holds in-memory job inputs (frames) by job id. Lives only as long as the process. */
class MemoryInputRegistry<T : Any> {
    private val map = ConcurrentHashMap<String, T>()
    fun put(jobId: String, input: T) { map[jobId] = input }
    /** Returns the input once and removes it. */
    fun take(jobId: String): T? = map.remove(jobId)
    fun contains(jobId: String): Boolean = map.containsKey(jobId)
}

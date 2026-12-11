package com.edgecam.pipelinejni

import java.nio.ByteBuffer

/**
 * The JNI functions of libedgecam_jni (M3 spec 5.2), one-to-one with pipeline/jni/jni_entry.cpp. A handle is a native
 * job pointer; 0 means the job could not be allocated (resultJson(0) then reports internal "no job (out of memory)").
 * Frame and destination buffers must be direct; their capacity is what counts, position and limit are ignored and not
 * advanced. The string functions return null only if a string cannot be allocated (out of memory). Prefer
 * [PipelineJobs] and [PipelineJob], which check buffers first and release each handle exactly once.
 */
object NativePipeline {
    private val lock = Any()
    @Volatile private var loaded = false

    /**
     * Loads the library once: [libraryPath] through System.load (the host JVM tests, which pass the macOS
     * libedgecam_jni.dylib), null through System.loadLibrary("edgecam_jni") (Android). Once loaded, later calls do
     * nothing, whatever path they give.
     */
    fun load(libraryPath: String? = null) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            if (libraryPath != null) System.load(libraryPath) else System.loadLibrary("edgecam_jni")
            loaded = true
        }
    }

    external fun version(): String?
    external fun prepareMemory(manifestJson: String, colorJson: String, frames: Array<ByteBuffer>, shutterNs: Long): Long
    external fun prepareFolder(folder: String, shutterNs: Long): Long
    external fun run(handle: Long, calibrationDir: String, paramsJson: String, rotationDegrees: Int)
    external fun resultJson(handle: Long): String?
    external fun inputSummaryJson(handle: Long): String?
    external fun copyRgba(handle: Long, dst: ByteBuffer, rowBytes: Int): Boolean
    external fun copyGainMap(handle: Long, dst: ByteBuffer, rowBytes: Int): Boolean
    external fun writeLinearDng(handle: Long, path: String): String?
    external fun release(handle: Long)
}

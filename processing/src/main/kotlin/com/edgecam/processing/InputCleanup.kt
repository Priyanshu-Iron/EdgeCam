package com.edgecam.processing

import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.jobs.JobState
import com.edgecam.core.jobs.MemoryInputRegistry
import java.io.File

/**
 * Disposes of a finished job's input, after its DONE or FAILED record is on disk (JobQueue.onFinished). A failed job
 * is final (no retries), so its input goes the same way as a done one: the folder is deleted, or moved into bursts/
 * with "Keep input burst" (spec 4); a memory input still registered is released.
 */
class InputCleanup(private val inputs: MemoryInputRegistry<ShotInput>, private val keptBurstsDir: File) {
    /** Returns a warning sentence when the folder could not be removed, else null. Never throws. */
    fun dispose(record: JobRecord): String? {
        if (record.state != JobState.DONE && record.state != JobState.FAILED) return null
        inputs.take(record.jobId)?.release()
        if (record.input.kind != "folder") return null
        val folder = record.input.folder?.let(::File)?.takeIf { it.exists() } ?: return null
        return try {
            if (!record.keepInputBurst) {
                if (folder.deleteRecursively()) null else "input folder not deleted: ${folder.path}"
            } else {
                keptBurstsDir.mkdirs()
                val dest = File(keptBurstsDir, folder.name)
                val moved = !dest.exists() && (folder.renameTo(dest) ||
                    (runCatching { folder.copyRecursively(dest) }.getOrDefault(false) && folder.deleteRecursively()))
                if (moved) null else "input burst not moved to ${dest.path}"
            }
        } catch (e: Exception) {
            "input folder not removed: ${e::class.java.simpleName}: ${e.message}"
        }
    }

    /**
     * Start-up sweep (final review T12 a): deletes every entry of [inputsDir] (hdr-inputs/) whose path is not in
     * [protected] (the folders of jobs still queued or running, and of finished jobs kept with "Keep input burst").
     * Such folders are left by a crash between a record's write and its disposal, a pruned record, or a capture
     * cancelled while its burst was written. Returns a warning per entry that could not be deleted. Never throws.
     */
    fun sweepOrphans(inputsDir: File, protected: Set<String>): List<String> {
        val keep = protected.map(::norm).toSet()
        val entries = inputsDir.listFiles() ?: return emptyList()
        return entries.filter { norm(it.path) !in keep }.mapNotNull { entry ->
            try {
                if (entry.deleteRecursively()) null else "orphan input not deleted: ${entry.path}"
            } catch (e: Exception) {
                "orphan input not deleted: ${entry.path}: ${e::class.java.simpleName}: ${e.message}"
            }
        }
    }

    private fun norm(path: String): String = File(path).absoluteFile.normalize().path
}

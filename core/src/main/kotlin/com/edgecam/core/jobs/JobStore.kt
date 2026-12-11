package com.edgecam.core.jobs

import com.edgecam.core.writeAtomically
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class JobStore(private val dir: File) {
    @Volatile var problems: List<String> = emptyList()
        private set

    fun newJobId(nowMs: Long): String {
        val base = FORMAT.format(Instant.ofEpochMilli(nowMs))
        var id = base
        var n = 1
        while (file(id).exists()) { n++; id = "$base-$n" }
        return id
    }

    fun write(record: JobRecord) {
        dir.mkdirs()
        writeAtomically(file(record.jobId), JSON.encodeToString(JobRecord.serializer(), record))
    }

    fun all(): List<JobRecord> {
        val bad = mutableListOf<String>()
        val out = mutableListOf<JobRecord>()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedBy { it.name } ?: emptyList()
        for (f in files) {
            try {
                out += JSON.decodeFromString(JobRecord.serializer(), f.readText())
            } catch (e: Exception) {
                bad += f.name
            }
        }
        problems = bad
        return out.sortedWith(compareBy({ it.createdAtMs }, { it.jobId }))
    }

    fun delete(jobId: String) { file(jobId).delete() }

    private fun file(jobId: String) = File(dir, "$jobId.json")

    private companion object {
        val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC)
        val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    }
}

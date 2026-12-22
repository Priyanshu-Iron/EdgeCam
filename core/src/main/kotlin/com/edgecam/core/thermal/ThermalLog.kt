package com.edgecam.core.thermal

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The benchmark's thermal log as CSV (M7 spec 5.3); tools/edgecam_tools/bench_astro.py reads it. */
object ThermalLog {
    /** The source names of ThermalMonitor. */
    val COLUMNS = listOf("thermalStatus", "thermalHeadroom", "battery", "hardwareProperties", "sysfsThermal")
    const val INTERVAL_MS = 10_000L
    const val MAX_DURATION_MS = 3 * 3_600_000L

    fun header(): String = "elapsed_s,phase," + COLUMNS.joinToString(",")

    /** A source without a value, or with NaN, gets an empty cell. */
    fun row(elapsedMs: Long, phase: Int, latest: Map<String, Float?>): String {
        val cells = COLUMNS.map { name -> latest[name]?.takeIf { it.isFinite() }?.let { "%.2f".format(Locale.ROOT, it) }.orEmpty() }
        return "%.1f,%d,".format(Locale.ROOT, elapsedMs / 1000.0, phase) + cells.joinToString(",")
    }

    fun fileName(startEpochMs: Long, zone: ZoneId): String =
        DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss", Locale.ROOT).withZone(zone).format(Instant.ofEpochMilli(startEpochMs)) + ".csv"
}

package com.edgecam.camera

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.HardwarePropertiesManager
import android.os.PowerManager
import android.os.SystemClock
import com.edgecam.core.TemperatureSample
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Reads the five temperature sources the probe cares about. While started it samples every source
 * once a second (a source that throws or returns NaN is skipped for that tick) into a ring buffer
 * holding the last hour, and keeps [severe] in step with the system thermal status.
 */
class ThermalMonitor(
    private val context: Context,
    private val headroomReader: () -> Float = {
        context.getSystemService(PowerManager::class.java).getThermalHeadroom(0)
    },
) {
    /** A source that has nothing to report, with the reason to show in the M0 report. */
    private class Unavailable(reason: String) : Exception(reason)

    private val powerManager = context.getSystemService(PowerManager::class.java)
    private val sources: Map<String, () -> Float> = linkedMapOf(
        "thermalStatus" to { powerManager.currentThermalStatus.toFloat() },
        "thermalHeadroom" to ::readHeadroomThrottled,
        "battery" to ::readBattery,
        "hardwareProperties" to ::readHardwareProperties,
        "sysfsThermal" to ::readSysfs,
    )

    private val lock = Any()
    private val buffer = ArrayDeque<TemperatureSample>()
    private var probeErrors: Map<String, String> = emptyMap()
    private var executor: ScheduledExecutorService? = null
    private var ticker: ScheduledFuture<*>? = null
    private val _severe = MutableStateFlow(isSevere(powerManager.currentThermalStatus))
    val severe: StateFlow<Boolean> = _severe.asStateFlow()

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        _severe.value = isSevere(status)
    }

    /** Tries each source once. True if it returned a value; [probeErrors] says why not. */
    fun probeSources(): Map<String, Boolean> {
        val results = linkedMapOf<String, Boolean>()
        val errors = linkedMapOf<String, String>()
        for ((name, read) in sources) {
            try {
                if (read().isNaN()) {
                    results[name] = false
                    errors[name] = "returned NaN"
                } else {
                    results[name] = true
                }
            } catch (e: Unavailable) {
                results[name] = false
                errors[name] = e.message.orEmpty()
            } catch (e: Exception) {
                results[name] = false
                errors[name] = "${e.javaClass.simpleName}: ${e.message}"
            }
        }
        synchronized(lock) { probeErrors = errors }
        return results
    }

    /** For each source that did not return a value in the latest [probeSources] call, why not. */
    fun probeErrors(): Map<String, String> = synchronized(lock) { probeErrors }

    fun start() {
        synchronized(lock) {
            if (executor != null) return
            val scheduler = Executors.newSingleThreadScheduledExecutor { Thread(it, "EdgeCamThermal") }
            executor = scheduler
            _severe.value = isSevere(powerManager.currentThermalStatus)
            powerManager.addThermalStatusListener(scheduler, thermalListener)
            ticker = scheduler.scheduleAtFixedRate(::sampleOnce, 0, 1, TimeUnit.SECONDS)
        }
    }

    fun stop() {
        val scheduler = synchronized(lock) {
            val current = executor ?: return
            executor = null
            ticker?.cancel(false)
            ticker = null
            current
        }
        powerManager.removeThermalStatusListener(thermalListener)
        scheduler.shutdown()
    }

    /** Samples with fromNs <= timestamp <= toNs (elapsedRealtimeNanos), ascending. */
    fun samples(fromNs: Long, toNs: Long): List<TemperatureSample> = synchronized(lock) {
        buffer.filter { it.timestampNs in fromNs..toNs }
    }

    private fun sampleOnce() {
        val now = SystemClock.elapsedRealtimeNanos()
        val taken = sources.mapNotNull { (name, read) ->
            val value = try {
                read()
            } catch (e: Exception) {
                return@mapNotNull null
            }
            if (value.isNaN()) null else TemperatureSample(now, name, value)
        }
        synchronized(lock) {
            buffer.addAll(taken)
            while (buffer.isNotEmpty() && buffer.first().timestampNs < now - RETENTION_NS) buffer.removeFirst()
        }
    }

    // The system returns NaN when getThermalHeadroom is called more than about once a second, so
    // a request less than a second after the last real call gets that call's outcome instead.
    private val headroomLock = Any()
    private var headroomAtNs = 0L
    private var headroomOutcome: Result<Float>? = null

    private fun readHeadroomThrottled(): Float = synchronized(headroomLock) {
        val now = SystemClock.elapsedRealtimeNanos()
        val cached = headroomOutcome
        if (cached != null && now - headroomAtNs < HEADROOM_MIN_INTERVAL_NS) return cached.getOrThrow()
        val outcome = runCatching { headroomReader() }
        headroomAtNs = now
        headroomOutcome = outcome
        outcome.getOrThrow()
    }

    private fun readBattery(): Float {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: throw Unavailable("no sticky battery broadcast")
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (tenths == Int.MIN_VALUE) throw Unavailable("battery broadcast has no temperature")
        return tenths / 10f
    }

    private fun readHardwareProperties(): Float {
        val manager = context.getSystemService(HardwarePropertiesManager::class.java)
            ?: throw Unavailable("no HardwarePropertiesManager")
        val values = manager.getDeviceTemperatures(
            HardwarePropertiesManager.DEVICE_TEMPERATURE_SKIN,
            HardwarePropertiesManager.TEMPERATURE_CURRENT,
        )
        if (values.isEmpty()) throw Unavailable("no skin temperature values")
        if (values[0] == HardwarePropertiesManager.UNDEFINED_TEMPERATURE) throw Unavailable("undefined temperature")
        return values[0]
    }

    /** The zone the sysfsThermal value comes from, e.g. "thermal_zone0 (battery)"; null if none is readable. */
    fun sysfsZone(): String? {
        val (zone, _) = firstReadableZone() ?: return null
        val type = try {
            File(zone, "type").readText().trim().ifEmpty { null }
        } catch (e: Exception) {
            null
        }
        return if (type != null) "${zone.name} ($type)" else zone.name
    }

    private fun readSysfs(): Float =
        firstReadableZone()?.second?.div(1000f) ?: throw Unavailable("no readable files")

    /** The lowest-numbered thermal zone whose temp file parses, with its raw (millidegree) value. */
    private fun firstReadableZone(): Pair<File, Float>? {
        val zones = File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") }
            ?.sortedBy { zoneIndex(it.name) }.orEmpty()
        for (zone in zones) {
            val raw = try {
                File(zone, "temp").readText().trim().toFloatOrNull()
            } catch (e: Exception) {
                null
            } ?: continue
            return zone to raw
        }
        return null
    }

    private fun isSevere(status: Int) = status >= PowerManager.THERMAL_STATUS_SEVERE

    private companion object {
        const val RETENTION_NS = 3_600_000_000_000L
        const val HEADROOM_MIN_INTERVAL_NS = 1_000_000_000L
    }
}

/** Numeric suffix of "thermal_zoneN"; names without one sort last. */
internal fun zoneIndex(name: String): Int = name.removePrefix("thermal_zone").toIntOrNull() ?: Int.MAX_VALUE

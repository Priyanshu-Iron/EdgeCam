package com.edgecam.camera

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SensorLoggingTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val sourceKeys = setOf("thermalStatus", "thermalHeadroom", "battery", "hardwareProperties", "sysfsThermal")

    @Test
    fun gyro_deliversMonotonicSamplesInWindow() {
        val gyro = GyroRecorder(context)
        gyro.start()
        try {
            Thread.sleep(1000)
            val now = SystemClock.elapsedRealtimeNanos()
            val window = gyro.samples(now - 1_000_000_000L, now)
            Log.i("EdgeCam", "gyro samples in 1 s window: ${window.size}")
            assertTrue("expected at least 50 samples, got ${window.size}", window.size >= 50)
            for (i in 1 until window.size) {
                assertTrue(window[i].timestampNs > window[i - 1].timestampNs)
            }
            assertTrue(window.all { it.timestampNs in (now - 1_000_000_000L)..now })
            val latest = gyro.latestTimestampNs()
            assertNotNull(latest)
            val ageNs = SystemClock.elapsedRealtimeNanos() - latest!!
            assertTrue("latest sample is ${ageNs / 1_000_000} ms old", ageNs in 0..100_000_000L)
        } finally {
            gyro.stop()
        }
    }

    @Test
    fun gyro_stopStopsDelivery() {
        val gyro = GyroRecorder(context)
        gyro.start()
        Thread.sleep(500)
        gyro.stop()
        Thread.sleep(300)
        val before = gyro.latestTimestampNs()
        Thread.sleep(300)
        assertNotNull(before)
        assertEquals(before, gyro.latestTimestampNs())
    }

    @Test
    fun gyro_startTwiceAndStopTwice_isHarmless() {
        val gyro = GyroRecorder(context)
        gyro.start()
        gyro.start()
        Thread.sleep(500)
        assertNotNull(gyro.latestTimestampNs())
        gyro.stop()
        gyro.stop()
        gyro.start()
        Thread.sleep(300)
        val now = SystemClock.elapsedRealtimeNanos()
        val window = gyro.samples(now - 200_000_000L, now)
        for (i in 1 until window.size) {
            assertTrue("duplicate or unordered timestamps after double start", window[i].timestampNs > window[i - 1].timestampNs)
        }
        gyro.stop()
    }

    @Test
    fun gyro_dropsSamplesOlderThanTwentySeconds() {
        val retentionNs = 500_000_000L
        val gyro = GyroRecorder(context, retentionNs)
        gyro.start()
        try {
            Thread.sleep(1500)
            val all = gyro.samples(0L, Long.MAX_VALUE)
            assertTrue(all.isNotEmpty())
            val newest = all.last().timestampNs
            assertTrue(
                "oldest retained sample is ${(newest - all.first().timestampNs) / 1_000_000} ms behind newest",
                all.first().timestampNs >= newest - retentionNs,
            )
        } finally {
            gyro.stop()
        }
    }

    @Test
    fun thermal_probeSourcesReportsEverySource_withoutThrowing() {
        val result = ThermalMonitor(context).probeSources()
        Log.i("EdgeCam", "thermal sources: $result")
        assertEquals(sourceKeys, result.keys)
        assertEquals(true, result["battery"])
    }

    @Test
    fun thermal_probeErrorsExplainsEveryUnavailableSource() {
        val monitor = ThermalMonitor(context)
        val sources = monitor.probeSources()
        val errors = monitor.probeErrors()
        Log.i("EdgeCam", "thermal probe errors: $errors")
        for ((name, ok) in sources) {
            if (ok) {
                assertFalse("$name worked but has an error entry", errors.containsKey(name))
            } else {
                assertTrue("$name unavailable without a reason", !errors[name].isNullOrBlank())
            }
        }
        assertTrue(sourceKeys.containsAll(errors.keys))
    }

    @Test
    fun thermal_samplesOncePerSecond() {
        val monitor = ThermalMonitor(context)
        monitor.start()
        try {
            Thread.sleep(3500)
        } finally {
            monitor.stop()
        }
        val all = monitor.samples(0L, Long.MAX_VALUE)
        Log.i("EdgeCam", "thermal last values: ${all.groupBy { it.source }.mapValues { it.value.last().value }}")
        val battery = all.filter { it.source == "battery" }
        assertTrue("battery samples: ${battery.size}", battery.size in 3..4)
        assertTrue(battery.all { it.value in 0f..80f })
    }

    @Test
    fun thermal_headroomIsCalledAtMostOncePerSecond() {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val monitor = ThermalMonitor(context, headroomReader = { calls.incrementAndGet(); 0.5f })
        monitor.probeSources()
        monitor.probeSources()
        assertEquals("two back-to-back probes", 1, calls.get())
        monitor.start()
        try {
            Thread.sleep(2500)
        } finally {
            monitor.stop()
        }
        Log.i("EdgeCam", "headroom reader calls: ${calls.get()}")
        assertTrue("reader called ${calls.get()} times", calls.get() in 2..4)
    }

    @Test
    fun thermal_sysfsZoneNamesTheZoneWhenSysfsWorks() {
        val monitor = ThermalMonitor(context)
        val works = monitor.probeSources()["sysfsThermal"] == true
        val zone = monitor.sysfsZone()
        Log.i("EdgeCam", "sysfs zone: $zone")
        if (works) {
            assertTrue("zone was $zone", zone != null && zone.startsWith("thermal_zone"))
        } else {
            assertEquals(null, zone)
        }
    }

    @Test
    fun thermal_zoneIndexOrdersNumerically() {
        assertTrue(zoneIndex("thermal_zone2") < zoneIndex("thermal_zone10"))
        val sorted = listOf("thermal_zone10", "thermal_zone2", "thermal_zone0").sortedBy { zoneIndex(it) }
        assertEquals(listOf("thermal_zone0", "thermal_zone2", "thermal_zone10"), sorted)
    }

    @Test
    fun thermal_severeReflectsCurrentStatus() {
        val monitor = ThermalMonitor(context)
        monitor.start()
        try {
            val status = context.getSystemService(PowerManager::class.java).currentThermalStatus
            assertEquals(status >= PowerManager.THERMAL_STATUS_SEVERE, monitor.severe.value)
        } finally {
            monitor.stop()
        }
    }
}

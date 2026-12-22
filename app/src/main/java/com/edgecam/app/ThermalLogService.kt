package com.edgecam.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.edgecam.camera.ThermalMonitor
import com.edgecam.core.thermal.ThermalLog
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Writes the phone's temperatures to a CSV every 10 s while other camera apps are in front (M7 spec 5.3). It never touches the
 * camera. Runs on the main thread: a row is one short line, flushed at once so that a killed process loses nothing.
 */
class ThermalLogService : Service() {
    data class Running(val file: String, val phase: Int, val batteryC: Float?)

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var monitor: ThermalMonitor
    private var wakeLock: PowerManager.WakeLock? = null
    private var writer: FileWriter? = null
    private var file = ""
    private var startMs = 0L
    private var phase = 0

    private val tick = object : Runnable {
        override fun run() {
            if (SystemClock.elapsedRealtime() - startMs >= ThermalLog.MAX_DURATION_MS) return stopSelf()
            handler.postDelayed(this, ThermalLog.INTERVAL_MS)
            writeRow()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> begin()
            ACTION_NEXT_PHASE -> if (writer != null) { phase++; writeRow() } else stopSelf()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL_ID, "Thermal log", NotificationManager.IMPORTANCE_LOW))
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        startForeground(NOTIFICATION_ID, notification(null), type)
        if (writer != null) return
        try {
            val dir = File(getExternalFilesDir(null) ?: filesDir, "thermal").apply { mkdirs() }
            file = ThermalLog.fileName(System.currentTimeMillis(), ZoneId.systemDefault())
            writer = FileWriter(File(dir, file)).apply { write(ThermalLog.header() + "\n"); flush() }
        } catch (e: IOException) {
            return fail(e)
        }
        startMs = SystemClock.elapsedRealtime()
        // Without it the rows stop when the screen turns off between two runs.
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EdgeCam:thermalLog")
            .apply { acquire(ThermalLog.MAX_DURATION_MS) }
        monitor = ThermalMonitor(this).apply { start() }
        _running.value = Running(file, phase, null)
        handler.postDelayed(tick, FIRST_ROW_MS) // the monitor samples at once, on its own thread
    }

    private fun writeRow() {
        val now = SystemClock.elapsedRealtimeNanos()
        val latest = monitor.samples(now - ThermalLog.INTERVAL_MS * 1_000_000, now).associate { it.source to it.value }
        try {
            writer?.apply { write(ThermalLog.row(SystemClock.elapsedRealtime() - startMs, phase, latest) + "\n"); flush() }
        } catch (e: IOException) {
            return fail(e)
        }
        _running.value = Running(file, phase, latest["battery"])
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(latest["battery"]))
    }

    private fun fail(e: IOException) {
        Log.e(TAG, "thermal log stopped", e)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        if (::monitor.isInitialized) monitor.stop()
        runCatching { writer?.close() }
        wakeLock?.let { if (it.isHeld) it.release() }
        _running.value = null
        super.onDestroy()
    }

    private fun notification(batteryC: Float?): Notification {
        fun action(title: String, action: String) = Notification.Action.Builder(
            null, title, PendingIntent.getService(this, 0, intent(this, action), PendingIntent.FLAG_IMMUTABLE),
        ).build()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .setContentTitle("Thermal log, phase $phase")
            .setContentText(batteryC?.let { "Battery %.1f °C".format(it) } ?: "Reading the battery temperature")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(action("Next phase", ACTION_NEXT_PHASE))
            .addAction(action("Stop", ACTION_STOP))
            .build()
    }

    companion object {
        private const val TAG = "ThermalLogService"
        private const val CHANNEL_ID = "thermalLog"
        private const val NOTIFICATION_ID = 3002
        private const val FIRST_ROW_MS = 500L
        const val ACTION_START = "com.edgecam.app.thermal.START"
        const val ACTION_NEXT_PHASE = "com.edgecam.app.thermal.NEXT_PHASE"
        const val ACTION_STOP = "com.edgecam.app.thermal.STOP"

        private val _running = MutableStateFlow<Running?>(null)
        /** Null while no log is being written. */
        val running: StateFlow<Running?> = _running.asStateFlow()

        fun intent(context: Context, action: String): Intent = Intent(context, ThermalLogService::class.java).setAction(action)
    }
}

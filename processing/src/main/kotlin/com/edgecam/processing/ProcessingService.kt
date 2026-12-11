package com.edgecam.processing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the process in the foreground while jobs are queued or running (spec D17): type mediaProcessing on API 35+,
 * dataSync below. The notification says "Processing <n> photo(s)"; the service stops itself when the queue's active
 * count reaches 0. The jobs themselves run in [ProcessingHub]'s queue, not here.
 */
class ProcessingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null
    @Volatile private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Processing", NotificationManager.IMPORTANCE_LOW),
        )
        val type = if (Build.VERSION.SDK_INT >= 35) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        // Foreground first (within the platform's deadline), then the hub, whose first creation reads the job store.
        startForeground(NOTIFICATION_ID, notification(null), type)
        val queue = ProcessingHub.get(this).queue
        if (queue.active.value == 0) {
            // Nothing to do (or the work finished before this start arrived; StateFlow does not re-emit an equal 0).
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        manager.notify(NOTIFICATION_ID, notification(queue.active.value))
        if (watcher == null) {
            watcher = scope.launch {
                queue.active.collect { n ->
                    if (n == 0) {
                        // A start that arrived after this one keeps the service (stopSelfResult ignores older ids).
                        if (stopSelfResult(lastStartId)) stopForeground(STOP_FOREGROUND_REMOVE)
                    } else {
                        manager.notify(NOTIFICATION_ID, notification(n))
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /** [n] null: count not known yet. */
    private fun notification(n: Int?): Notification = Notification.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_menu_camera)
        .setContentTitle("EdgeCam")
        .setContentText(if (n == null) "Processing photos" else "Processing $n photo(s)")
        .setOngoing(true)
        .build()

    private companion object {
        const val CHANNEL_ID = "processing"
        const val NOTIFICATION_ID = 3001
    }
}

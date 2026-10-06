package com.edgecam.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.edgecam.core.GyroSample

/**
 * Records TYPE_GYROSCOPE at SENSOR_DELAY_FASTEST into a ring buffer holding the last [retentionNs]
 * of sensor time. Timestamps are the raw SensorEvent.timestamp values. With no gyroscope on the
 * phone, [start] does nothing and [samples] is empty.
 */
class GyroRecorder(context: Context, private val retentionNs: Long = 20_000_000_000L) {
    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val gyroscope: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val buffer = ArrayDeque<GyroSample>()
    private val lock = Any()
    private var thread: HandlerThread? = null

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val sample = GyroSample(event.timestamp, event.values[0], event.values[1], event.values[2])
            synchronized(lock) {
                buffer.addLast(sample)
                while (buffer.first().timestampNs < sample.timestampNs - retentionNs) buffer.removeFirst()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    fun start() {
        val sensor = gyroscope ?: return
        synchronized(lock) {
            if (thread != null) return
            val sensorThread = HandlerThread("EdgeCamGyro").also { it.start() }
            val registered = sensorManager.registerListener(
                listener, sensor, SensorManager.SENSOR_DELAY_FASTEST, Handler(sensorThread.looper),
            )
            if (registered) thread = sensorThread else sensorThread.quitSafely()
        }
    }

    fun stop() {
        val sensorThread = synchronized(lock) {
            val current = thread ?: return
            thread = null
            current
        }
        sensorManager.unregisterListener(listener)
        sensorThread.quitSafely()
    }

    /** Samples with fromNs <= timestamp <= toNs, ascending. */
    fun samples(fromNs: Long, toNs: Long): List<GyroSample> = synchronized(lock) {
        buffer.filter { it.timestampNs in fromNs..toNs }
    }

    fun latestTimestampNs(): Long? = synchronized(lock) { buffer.lastOrNull()?.timestampNs }
}

package com.edgecam.camera.probe.tests

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.os.SystemClock
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import com.edgecam.core.probe.ProbeTest
import com.edgecam.core.verdicts.ClockVerdict
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Compares the camera and gyro timestamps with [SystemClock.elapsedRealtimeNanos] (the clock the manifest aligns on). */
class ClockCheckTest(private val env: ProbeEnvironment) : ProbeTest {
    override val name = ProbeTestNames.CLOCK_CHECK
    override val timeoutMs = 30_000L

    override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
        env.gyro.start()
        var nowAtFrameNs = 0L
        var gyroMinusNowNs: Long? = null
        val burst = env.capturer.capture(
            CaptureSettings(cameraId, 1, rawFormat(env, cameraId), withPreview = false, persist = false),
        ) { _, _, _ ->
            nowAtFrameNs = SystemClock.elapsedRealtimeNanos()
            val gyroNs = env.gyro.latestTimestampNs()
            val after = SystemClock.elapsedRealtimeNanos()
            gyroMinusNowNs = gyroNs?.let { it - after }
        }
        val cameraMinusNowNs = burst.manifest.frames.first().sensorTimestampNs - nowAtFrameNs
        val gyroDelta = gyroMinusNowNs
        val evidence = JsonObject(
            mapOf(
                "cameraMinusNowNs" to JsonPrimitive(cameraMinusNowNs),
                "gyroMinusNowNs" to (gyroDelta?.let { JsonPrimitive(it) } ?: JsonNull),
            ),
        )
        if (gyroDelta == null) return TestResult(Verdict.INCONCLUSIVE, reason = "no gyro samples", evidence = evidence)
        return TestResult(ClockVerdict.evaluate(cameraMinusNowNs, gyroDelta), evidence = evidence)
    }
}

/** RAW16 if the camera advertises it, else RAW10. Throws IllegalStateException when neither is advertised. */
internal fun rawFormat(env: ProbeEnvironment, cameraId: String): Int {
    val map = env.dumper.characteristics(cameraId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
    return listOf(ImageFormat.RAW_SENSOR, ImageFormat.RAW10).firstOrNull { !map?.getOutputSizes(it).isNullOrEmpty() }
        ?: error("camera $cameraId advertises neither RAW16 nor RAW10")
}

package com.edgecam.processing

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.edgecam.core.night.NightParams
import com.edgecam.core.night.NightSettings
import com.edgecam.pipelinejni.ImageSize
import com.edgecam.pipelinejni.NativePipeline
import com.edgecam.pipelinejni.PipelineJobs
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Runs on the phone in Task 15: the arm64 libedgecam_jni.so on the synthetic burst of Task 6's host test. */
@RunWith(AndroidJUnit4::class)
class NativePipelineDeviceTest {
    private val width = 256
    private val height = 192
    private val frameCount = 4

    /** A flat field: black 64 + signal 200 + Gaussian shot and read noise, little-endian uint16 in a direct buffer. */
    private fun frame(index: Int): ByteBuffer {
        val random = Random(index.toLong())
        val sigma = sqrt(0.5 * 200 + 4)
        val buffer = ByteBuffer.allocateDirect(width * height * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(width * height) {
            buffer.putShort((64 + 200 + (random.nextGaussian() * sigma).roundToInt()).toShort())
        }
        buffer.flip()
        return buffer
    }

    private val manifestJson: String = buildString {
        append("""{"schema": 1, "cameraId": "0", "model": "HostTest", "buildFingerprint": "host/test/0",""")
        append(""" "width": $width, "height": $height, "captureFormat": "RAW16", "cfa": "GBRG", "frames": [""")
        for (i in 0 until frameCount) {
            if (i > 0) append(", ")
            append("""{"sensorTimestampNs": ${1_000_000_000L + i * 33_000_000L}, "exposureTimeNs": 10000000, "iso": 1600,""")
            append(""" "dynamicBlackLevel": [64, 64, 64, 64], "dynamicWhiteLevel": 1023,""")
            append(""" "noiseProfile": [1e-4, 1e-6, 1e-4, 1e-6, 1e-4, 1e-6, 1e-4, 1e-6],""")
            append(""" "neutralPoint": [1, 1, 1], "colorTransform": [1, 0, 0, 0, 1, 0, 0, 0, 1],""")
            append(""" "complete": true, "dropped": false, "file": null}""")
        }
        append("""], "gyro": [], "temperatures": []}""")
    }

    private val colorJson = """{"colorMatrix1": null, "colorMatrix2": null, "forwardMatrix1": null, "forwardMatrix2": null,
        |"calibrationIlluminant1": 21, "calibrationIlluminant2": 17, "defaultCropOrigin": [8, 8], "defaultCropSize": [240, 176],
        |"make": "EdgeCam", "model": "HostTest", "uniqueCameraModel": "EdgeCam HostTest"}""".trimMargin()

    @Test
    fun runsNightPresetOnDevice() {
        NativePipeline.load()
        val params = NightParams.paramsJson(NightSettings(maxFrames = frameCount), keepRaw = false, gainMapSupported = true)
        PipelineJobs.prepareMemory(manifestJson, colorJson, List(frameCount) { frame(it) }, 0L).use { job ->
            job.run(null, params, 0)
            val result = job.result()
            assertTrue(result.ok, "status ${result.status}")
            assertEquals(ImageSize(240, 176), result.finished)
            val report = requireNotNull(result.report).jsonObject
            val night = report.getValue("night").jsonObject
            assertEquals("true", night.getValue("enabled").jsonPrimitive.content)
            assertEquals("default", night.getValue("keySource").jsonPrimitive.content)
            val adjustMs = report.getValue("timingsMs").jsonObject.getValue("nightAdjust").jsonPrimitive.double
            assertTrue(adjustMs > 0)
            Log.i("NativePipelineDeviceTest", "nightAdjustMs=$adjustMs night timingsMs ${result.timingsMs}")
        }
    }

    @Test
    fun runsSyntheticBurst() {
        NativePipeline.load()
        PipelineJobs.prepareMemory(manifestJson, colorJson, List(frameCount) { frame(it) }, 0L).use { job ->
            job.run(null, "{}", 0)
            val result = job.result()
            assertTrue(result.ok, "status ${result.status}")
            assertEquals(ImageSize(240, 176), result.finished)
            Log.i("NativePipelineDeviceTest", "timingsMs ${result.timingsMs}")

            val rgba = ByteBuffer.allocateDirect(240 * 176 * 4)
            assertTrue(job.copyRgba(rgba, 240 * 4))
            for (i in 0 until 240 * 176) assertEquals(255, rgba.get(i * 4 + 3).toInt() and 0xFF, "alpha at pixel $i")
            val centre = (88 * 240 + 120) * 4
            val (r, g, b) = (0..2).map { rgba.get(centre + it).toInt() and 0xFF }
            assertTrue(abs(r - g) <= 2 && abs(g - b) <= 2 && abs(r - b) <= 2, "centre RGB $r $g $b")
        }
    }
}

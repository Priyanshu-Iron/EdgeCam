package com.edgecam.pipelinejni

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Runs the real libedgecam_jni (host build, path from the edgecam.jniLib system property) on a synthetic burst. */
class NativePipelineHostTest {
    private val width = 256
    private val height = 192
    private val frameCount = 4

    @BeforeTest
    fun loadLibrary() {
        val path = System.getProperty("edgecam.jniLib")
        require(!path.isNullOrEmpty()) { "system property edgecam.jniLib is not set (run through Gradle)" }
        NativePipeline.load(path)
    }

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

    private fun frames(): List<ByteBuffer> = List(frameCount) { frame(it) }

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

    private fun prepare(): PipelineJob = PipelineJobs.prepareMemory(manifestJson, colorJson, frames(), 0L)

    @Test
    fun runsUncalibrated() {
        prepare().use { job ->
            job.run(null, "{}", 0)
            val result = job.result()
            assertTrue(result.ok, "status ${result.status}")
            assertEquals(ImageSize(240, 176), result.finished)
            val gainMap = result.gainMap!!
            assertEquals(60, gainMap.width)
            assertEquals(44, gainMap.height)

            val rgba = ByteBuffer.allocateDirect(240 * 176 * 4)
            assertTrue(job.copyRgba(rgba, 240 * 4))
            for (i in 0 until 240 * 176) assertEquals(255, rgba.get(i * 4 + 3).toInt() and 0xFF, "alpha at pixel $i")
            val centre = (88 * 240 + 120) * 4
            val (r, g, b) = (0..2).map { rgba.get(centre + it).toInt() and 0xFF }
            assertTrue(abs(r - g) <= 2 && abs(g - b) <= 2 && abs(r - b) <= 2, "centre RGB $r $g $b")
        }
    }

    @Test
    fun rotates() {
        prepare().use { job ->
            job.run(null, "{}", 90)
            val result = job.result()
            assertTrue(result.ok, "status ${result.status}")
            assertEquals(ImageSize(176, 240), result.finished)
            assertEquals(44, result.gainMap!!.width)
            assertEquals(60, result.gainMap.height)
            assertEquals(90, result.rotationDegrees)
        }
    }

    @Test
    fun reportsErrors() {
        val small = Array(frameCount) { ByteBuffer.allocateDirect(1000).order(ByteOrder.LITTLE_ENDIAN) }
        val handle = NativePipeline.prepareMemory(manifestJson, colorJson, small, 0L)
        try {
            assertTrue(handle != 0L)
            val status = Json.parseToJsonElement(NativePipeline.resultJson(handle)!!).jsonObject["status"]!!.jsonObject
            assertEquals("invalidInput", status["code"]!!.jsonPrimitive.content)
            val message = status["message"]!!.jsonPrimitive.content
            assertTrue("expected 98304" in message, message)
        } finally {
            NativePipeline.release(handle)
        }
    }

    @Test
    fun rejectsHeapBuffers() {
        val heap = frames().toMutableList().also { it[1] = ByteBuffer.allocate(width * height * 2) }
        assertFailsWith<IllegalArgumentException> { PipelineJobs.prepareMemory(manifestJson, colorJson, heap, 0L) }
        assertFailsWith<IllegalArgumentException> { PipelineJobs.prepareMemory(manifestJson, colorJson, emptyList(), 0L) }
        val uneven = frames().toMutableList().also { it[2] = ByteBuffer.allocateDirect(width * height * 2 + 2) }
        assertFailsWith<IllegalArgumentException> { PipelineJobs.prepareMemory(manifestJson, colorJson, uneven, 0L) }
    }

    @Test
    fun closeIsIdempotent() {
        val job = prepare()
        job.close()
        job.close()
        assertFailsWith<IllegalStateException> { job.result() }
        assertFailsWith<IllegalStateException> { job.run(null, "{}", 0) }
    }

    @Test
    fun resultKeepsReportFields() {
        prepare().use { job ->
            job.run(null, "{}", 0)
            val report = assertNotNull(job.result().report).jsonObject
            assertEquals(JsonPrimitive("none"), report["calibration"], "uncalibrated run")
            assertTrue(report["warnings"] is JsonArray)
            assertFalse(report["bracket"]!!.jsonObject["present"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun refusedRunParsesAndCanRunAgain() {
        prepare().use { job ->
            job.run(null, "{}", 45)
            val refused = job.result()
            assertFalse(refused.ok)
            assertEquals("invalidInput", refused.status.code)
            assertNull(refused.finished)
            assertNull(refused.gainMap)
            assertFalse(job.copyRgba(ByteBuffer.allocateDirect(240 * 176 * 4), 240 * 4))
            job.run(null, "{}", 0)
            assertTrue(job.result().ok)
        }
    }

    @Test
    fun copyFailsIntoSmallBuffer() {
        prepare().use { job ->
            job.run(null, "{}", 0)
            assertFalse(job.copyRgba(ByteBuffer.allocateDirect(240 * 176 * 4 - 1), 240 * 4))
            assertFalse(job.copyGainMap(ByteBuffer.allocateDirect(10), 60))
            assertTrue(job.copyGainMap(ByteBuffer.allocateDirect(60 * 44), 60))
        }
    }

    @Test
    fun prepareFolderReportsMissingFolder() {
        PipelineJobs.prepareFolder("/nonexistent/edgecam-burst", 0L).use { job ->
            val result = job.result()
            assertEquals("invalidInput", result.status.code)
            assertNull(result.finished)
            job.run(null, "{}", 0)   // a failed prepare: run does nothing
            assertEquals("invalidInput", job.result().status.code)
        }
    }

    @Test
    fun rejectsBigEndianBuffers() {
        val big = frames().toMutableList().also { it[3] = ByteBuffer.allocateDirect(width * height * 2) }  // BIG_ENDIAN
        val error = assertFailsWith<IllegalArgumentException> { PipelineJobs.prepareMemory(manifestJson, colorJson, big, 0L) }
        assertTrue("little-endian" in error.message.orEmpty(), error.message)
    }

    @Test
    fun closeWhileRunning() {
        val job = prepare()
        val started = CountDownLatch(1)
        var failure: Throwable? = null
        val worker = Thread {
            started.countDown()
            try {
                job.run(null, "{}", 0)
            } catch (e: IllegalStateException) {
                // close() won the lock first: allowed
            } catch (e: Throwable) {
                failure = e
            }
        }
        worker.start()
        assertTrue(started.await(10, TimeUnit.SECONDS))
        job.close()
        worker.join(60_000)
        assertFalse(worker.isAlive)
        assertNull(failure)
        assertFailsWith<IllegalStateException> { job.result() }
        assertFailsWith<IllegalStateException> { job.copyRgba(ByteBuffer.allocateDirect(4), 4) }
        job.close()
    }
}

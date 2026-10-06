package com.edgecam.camera

import android.Manifest
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.ExifInterface
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.edgecam.core.BurstManifest
import com.edgecam.core.BurstManifestJson
import com.edgecam.core.BurstStore
import com.edgecam.core.InsufficientSpaceException
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BurstCapturerTest {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(CameraManager::class.java)
    private val main = roles.main
    private val mainCharacteristics = manager.getCameraCharacteristics(main)
    private val gyro = GyroRecorder(context)
    private val thermal = ThermalMonitor(context)
    private lateinit var root: File

    @Before
    fun setUp() {
        root = File(context.getExternalFilesDir(null), "test_bursts_${System.nanoTime()}")
        assertTrue(root.mkdirs())
    }

    @After
    fun tearDown() {
        gyro.stop()
        thermal.stop()
        root.deleteRecursively()
    }

    private fun capturer(store: BurstStore = BurstStore(root)) = BurstCapturer(context, gyro, thermal, store)

    private fun largestSize(format: Int): Size? =
        mainCharacteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            .getOutputSizes(format)?.maxByOrNull { it.width.toLong() * it.height }

    private fun readManifest(folder: File): BurstManifest = BurstManifestJson.decode(File(folder, "burst.json").readText())

    private fun dngSize(file: File): Size {
        val exif = ExifInterface(file)
        return Size(exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, -1), exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, -1))
    }

    @Test
    fun threeFrameAutoBurst_writesDngsAndManifest() = runBlocking<Unit> {
        val started = SystemClock.elapsedRealtime()
        val burst = capturer().capture(CaptureSettings(main, 3, ImageFormat.RAW_SENSOR))
        val elapsedMs = SystemClock.elapsedRealtime() - started
        val folder = assertNotNull(burst.folder)

        assertEquals(
            setOf("frame_00.dng", "frame_01.dng", "frame_02.dng", "burst.json", "shading_00.bin", "shading_01.bin", "shading_02.bin"),
            folder.list()!!.toSet(),
        )
        val manifest = readManifest(folder)
        assertEquals(burst.manifest, manifest)
        assertEquals(3, manifest.frames.size)
        assertTrue(manifest.frames.all { it.complete && !it.dropped })
        manifest.frames.forEach {
            assertNotNull(it.noiseProfile)
            assertNotNull(it.exposureTimeNs)
            assertNotNull(it.iso)
        }
        assertEquals(1, manifest.frames.map { it.exposureTimeNs }.distinct().size)
        assertEquals(1, manifest.frames.map { it.iso }.distinct().size)
        assertEquals(Size(manifest.width, manifest.height), dngSize(File(folder, "frame_00.dng")))
        val expectedCfa = when (mainCharacteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
            else -> "unsupported"
        }
        assertEquals(expectedCfa, manifest.cfa)
        assertTrue(manifest.gyro.isNotEmpty())
        assertTrue(manifest.gyro.first().timestampNs < manifest.frames.first().sensorTimestampNs)
        assertTrue(manifest.gyro.last().timestampNs > manifest.frames.last().sensorTimestampNs)

        val first = manifest.frames.first()
        val intervalsMs = manifest.frames.zipWithNext { a, b -> (b.sensorTimestampNs - a.sensorTimestampNs) / 1e6 }
        Log.i(TAG, "3-frame RAW16 burst: capture call to manifest ${elapsedMs} ms; frame intervals $intervalsMs ms; " +
            "exposure ${first.exposureTimeNs} ns, ISO ${first.iso}, frame duration ${first.frameDurationNs} ns")
        Log.i(TAG, "noiseProfile=${first.noiseProfile} dynamicBlackLevel=${first.dynamicBlackLevel} " +
            "dynamicWhiteLevel=${first.dynamicWhiteLevel} shadingFile=${first.shadingFile} " +
            "shading bytes=${File(folder, "shading_00.bin").length()}")
        Log.i(TAG, "vendor result tags readable: ${first.vendorTags.size}; first names: ${first.vendorTags.keys.take(15)}")
        Log.i(TAG, "gyro samples ${manifest.gyro.size}, temperature samples ${manifest.temperatures.size}")
    }

    @Test
    fun manualBurst_usesRequestedExposureAndIso() = runBlocking<Unit> {
        val minIso = mainCharacteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!.lower
        val exposureNs = 10_000_000L
        val burst = capturer().capture(
            CaptureSettings(main, 3, ImageFormat.RAW_SENSOR, manual = true, exposureTimeNs = exposureNs, iso = minIso),
        )
        assertEquals(3, burst.manifest.frames.size)
        burst.manifest.frames.forEach {
            val reported = assertNotNull(it.exposureTimeNs)
            assertTrue("exposure $reported ns", kotlin.math.abs(reported - exposureNs) <= exposureNs * 0.05)
            assertEquals(minIso, it.iso)
        }
    }

    @Test
    fun onFrame_deliversEveryFrameAtFullSize() = runBlocking<Unit> {
        val calls = AtomicInteger()
        val fullSize = AtomicInteger()
        val onMain = AtomicInteger()
        val burst = capturer().capture(CaptureSettings(main, 3, ImageFormat.RAW_SENSOR, persist = false)) { _, frame, _ ->
            calls.incrementAndGet()
            if (frame.samples.remaining() == frame.width * frame.height) fullSize.incrementAndGet()
            if (Looper.myLooper() == Looper.getMainLooper()) onMain.incrementAndGet()
        }
        assertEquals(3, calls.get())
        assertEquals(3, fullSize.get())
        assertEquals(0, onMain.get())
        assertEquals(Size(burst.manifest.width, burst.manifest.height), largestSize(ImageFormat.RAW_SENSOR))
        assertNull(burst.folder)
        assertTrue(root.list()!!.isEmpty())
    }

    @Test
    fun raw10Burst_matchesRaw16Size() = runBlocking<Unit> {
        val raw10 = largestSize(ImageFormat.RAW10)
        Log.i(TAG, "RAW10 advertised: ${raw10 != null} ($raw10)")
        val settings = CaptureSettings(main, 2, ImageFormat.RAW10)
        if (raw10 == null) {
            assertFailsWith<IllegalArgumentException> { capturer().capture(settings) }
            return@runBlocking
        }
        val burst = capturer().capture(settings)
        val folder = assertNotNull(burst.folder)
        assertEquals("RAW10", burst.manifest.captureFormat)
        val raw16 = largestSize(ImageFormat.RAW_SENSOR)
        for (name in listOf("frame_00.dng", "frame_01.dng")) {
            assertEquals(raw16, dngSize(File(folder, name)))
        }
    }

    @Test
    fun oversizeFrameCount_isRejected() = runBlocking<Unit> {
        assertFailsWith<IllegalArgumentException> { capturer().capture(CaptureSettings(main, 31, ImageFormat.RAW_SENSOR)) }
    }

    @Test
    fun insufficientSpace_refusesBeforeOpeningCamera() = runBlocking<Unit> {
        val store = BurstStore(root) { 0L }
        assertFailsWith<InsufficientSpaceException> { capturer(store).capture(CaptureSettings(main, 3, ImageFormat.RAW_SENSOR)) }
        assertTrue(root.list()!!.isEmpty())
    }

    @Test
    fun captureFormatNotAdvertised_throwsBeforeOpeningCamera() = runBlocking<Unit> {
        assertFailsWith<IllegalArgumentException> {
            capturer().capture(CaptureSettings(main, 2, ImageFormat.RAW_SENSOR, size = Size(1, 1)))
        }
        assertTrue(root.list()!!.isEmpty())
    }

    @Test
    fun burstTimeout_raisesCameraFailure_andControllerClosesCleanly() = runBlocking<Unit> {
        val size = largestSize(ImageFormat.RAW_SENSOR)!!
        val controller = CameraSessionController(context, main)
        try {
            controller.open()
            controller.configure(RawStreamSpec(ImageFormat.RAW_SENSOR, size.width, size.height), null)
            val failure = assertFailsWith<CameraFailure> {
                controller.captureBurst({ _, _ -> }, frameCount = 3, timeoutMs = 1) { _, _ -> }
            }
            assertEquals("timed out after 1 ms", failure.message)
        } finally {
            controller.close()
        }
        controller.close()
        CameraSessionController(context, main).use { withTimeout(5_000) { it.open() } }
    }

    @Test
    fun cancellationDuringCapture_closesTheCamera() = runBlocking<Unit> {
        val job = launch(Dispatchers.Default) { capturer().capture(CaptureSettings(main, 3, ImageFormat.RAW_SENSOR)) }
        delay(500)
        job.cancelAndJoin()
        CameraSessionController(context, main).use { withTimeout(5_000) { it.open() } }
    }

    @Test
    fun twoBurstsBackToBack_bothSucceed() = runBlocking<Unit> {
        val capturer = capturer()
        val first = capturer.capture(CaptureSettings(main, 2, ImageFormat.RAW_SENSOR))
        val second = capturer.capture(CaptureSettings(main, 2, ImageFormat.RAW_SENSOR))
        val folders = listOf(assertNotNull(first.folder), assertNotNull(second.folder))
        assertNotEquals(folders[0], folders[1])
        for (folder in folders) {
            assertEquals(setOf("frame_00.dng", "frame_01.dng", "burst.json"), folder.list()!!.filter { !it.startsWith("shading_") }.toSet())
            assertTrue(readManifest(folder).frames.let { frames -> frames.size == 2 && frames.all { it.complete } })
        }
    }

    @Test
    fun ultrawideSingleFrame_outcomeIsRecorded() = runBlocking<Unit> {
        val ultrawide = roles.ultrawide
        Log.i(TAG, "ultrawide camera ID: $ultrawide")
        if (ultrawide == null) {
            assertNull(roles.ultrawide)
            return@runBlocking
        }
        val outcome: Any = withTimeout(60_000) {
            try {
                capturer().capture(CaptureSettings(ultrawide, 1, ImageFormat.RAW_SENSOR))
            } catch (e: CameraFailure) {
                e
            }
        }
        when (outcome) {
            is CapturedBurst -> {
                Log.i(TAG, "ultrawide $ultrawide: captured ${outcome.manifest.width}x${outcome.manifest.height}, frames ${outcome.manifest.frames}")
                assertEquals(1, outcome.manifest.frames.size)
                assertTrue(outcome.manifest.frames.single().complete)
            }
            is CameraFailure -> Log.i(TAG, "ultrawide $ultrawide: CameraFailure code=${outcome.code} message=${outcome.message}")
            else -> throw AssertionError("unexpected outcome $outcome")
        }
    }

    private companion object {
        const val TAG = "EdgeCam"

        /** Resolved once: probing the hidden IDs logs a line per candidate. */
        val roles: Roles by lazy {
            val context = ApplicationProvider.getApplicationContext<Context>()
            CameraRoles.resolve(CharacteristicsDumper(context.getSystemService(CameraManager::class.java)))
        }
    }
}

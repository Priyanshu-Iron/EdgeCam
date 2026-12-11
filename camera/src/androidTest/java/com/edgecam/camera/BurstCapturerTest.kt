package com.edgecam.camera

import android.Manifest
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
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
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun burstFrames_carryShadingFile_andNoGainMapWhenHalAppliedShading() = runBlocking<Unit> {
        val applied = mainCharacteristics.get(CameraCharacteristics.SENSOR_INFO_LENS_SHADING_APPLIED) == true
        val burst = capturer().capture(CaptureSettings(main, 3, ImageFormat.RAW_SENSOR))
        val folder = assertNotNull(burst.folder)
        val manifest = readManifest(folder)
        Log.i(TAG, "lensShadingApplied=$applied")
        manifest.frames.forEachIndexed { index, frame ->
            val shading = assertNotNull(frame.shadingFile, "frame $index has no shading file")
            assertTrue(File(folder, shading).length() > 0)
            val opcodes = dngOpcodeList2Ids(File(folder, checkNotNull(frame.file)))
            if (applied) assertFalse("frame $index DNG has a GainMap opcode (ids $opcodes)", 9 in opcodes)
        }
        // One shared map for the whole burst when the HAL applies shading.
        if (applied) {
            val maps = manifest.frames.map { File(folder, it.shadingFile!!).readBytes().toList() }.distinct()
            assertEquals(1, maps.size)
        }
    }

    /** Opcode IDs of every OpcodeList2 (tag 51009) in the DNG, walking IFD0 and its SubIFDs (tag 330). */
    private fun dngOpcodeList2Ids(file: File): List<Int> {
        val bytes = java.nio.ByteBuffer.wrap(file.readBytes())
        bytes.order(if (bytes.get(0) == 'I'.code.toByte()) java.nio.ByteOrder.LITTLE_ENDIAN else java.nio.ByteOrder.BIG_ENDIAN)
        val ids = mutableListOf<Int>()
        val visited = mutableSetOf<Int>()
        fun walk(offset: Int) {
            if (offset <= 0 || offset >= bytes.limit() - 2 || !visited.add(offset)) return
            val count = bytes.getShort(offset).toInt() and 0xFFFF
            for (i in 0 until count) {
                val e = offset + 2 + i * 12
                val tag = bytes.getShort(e).toInt() and 0xFFFF
                val type = bytes.getShort(e + 2).toInt() and 0xFFFF
                val n = bytes.getInt(e + 4)
                val typeSize = when (type) { 3 -> 2; 4 -> 4; else -> 1 }
                val dataAt = if (n.toLong() * typeSize <= 4) e + 8 else bytes.getInt(e + 8)
                when (tag) {
                    330 -> for (k in 0 until n) walk(bytes.getInt(dataAt + 4 * k))
                    51009 -> {
                        // Opcode lists are always big-endian whatever the TIFF byte order.
                        val list = bytes.duplicate().order(java.nio.ByteOrder.BIG_ENDIAN)
                        var opcodeAt = dataAt + 4
                        repeat(list.getInt(dataAt)) {
                            ids += list.getInt(opcodeAt)
                            opcodeAt += 16 + list.getInt(opcodeAt + 12)
                        }
                    }
                }
            }
            walk(bytes.getInt(offset + 2 + count * 12))
        }
        walk(bytes.getInt(4))
        return ids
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
    fun withoutStandardExposureControls_requestKeepsTemplateAeAndFrameDuration() = runBlocking<Unit> {
        val minIso = mainCharacteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!.lower
        val requests = java.util.concurrent.ConcurrentLinkedQueue<android.hardware.camera2.CaptureRequest>()
        capturer().capture(
            CaptureSettings(
                main, 1, ImageFormat.RAW_SENSOR, manual = true, exposureTimeNs = 10_000_000L, iso = minIso,
                frameDurationNs = 10_000_000L, persist = false, withPreview = false,
                standardExposureControls = false, expectedFrameTimeNs = 1_000_000_000L,
            ),
        ) { _, _, result -> result?.let { requests += it.request } }
        val request = requests.single()
        assertEquals(CameraMetadata.CONTROL_AE_MODE_ON, request.get(android.hardware.camera2.CaptureRequest.CONTROL_AE_MODE))
        assertNotEquals(10_000_000L, request.get(android.hardware.camera2.CaptureRequest.SENSOR_FRAME_DURATION))
        assertNotEquals(10_000_000L, request.get(android.hardware.camera2.CaptureRequest.SENSOR_EXPOSURE_TIME))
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
        AvailabilityWatcher(manager, main).use { watcher ->
            assertFailsWith<InsufficientSpaceException> { capturer(store).capture(CaptureSettings(main, 3, ImageFormat.RAW_SENSOR)) }
            Thread.sleep(QUIET_PERIOD_MS)
            assertFalse("camera $main was opened", watcher.unavailableSeen())
        }
        assertTrue(root.list()!!.isEmpty())
    }

    @Test
    fun captureFormatNotAdvertised_throwsBeforeOpeningCamera() = runBlocking<Unit> {
        AvailabilityWatcher(manager, main).use { watcher ->
            assertFailsWith<IllegalArgumentException> {
                capturer().capture(CaptureSettings(main, 2, ImageFormat.RAW_SENSOR, size = Size(1, 1)))
            }
            Thread.sleep(QUIET_PERIOD_MS)
            assertFalse("camera $main was opened", watcher.unavailableSeen())
        }
        assertTrue(root.list()!!.isEmpty())
    }

    @Test
    fun burstTimeout_raisesCameraFailure_andControllerClosesCleanly() = runBlocking<Unit> {
        val size = largestSize(ImageFormat.RAW_SENSOR)!!
        AvailabilityWatcher(manager, main).use { watcher ->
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
            assertTrue("camera $main never reported unavailable", watcher.unavailableSeen())
            assertTrue("camera $main still unavailable 5 s after close", watcher.awaitAvailable(5_000))
        }
    }

    @Test
    fun cancellationDuringCapture_closesTheCamera() = runBlocking<Unit> {
        AvailabilityWatcher(manager, main).use { watcher ->
            val job = launch(Dispatchers.Default) { capturer().capture(CaptureSettings(main, 3, ImageFormat.RAW_SENSOR)) }
            assertTrue("camera $main never opened", watcher.awaitUnavailable(5_000))
            job.cancelAndJoin()
            assertTrue("camera $main still unavailable 5 s after cancellation", watcher.awaitAvailable(5_000))
        }
        assertTrue(root.list()!!.isEmpty())
    }

    @Test
    fun cancellationFromOnFrame_closesTheCamera() = runBlocking<Unit> {
        val cancelled = AtomicBoolean(false)
        AvailabilityWatcher(manager, main).use { watcher ->
            lateinit var job: Job
            job = launch(Dispatchers.Default) {
                capturer().capture(CaptureSettings(main, 3, ImageFormat.RAW_SENSOR)) { _, _, _ ->
                    if (cancelled.compareAndSet(false, true)) job.cancel()
                }
            }
            job.join()
            assertTrue("onFrame never ran", cancelled.get())
            assertTrue(job.isCancelled)
            assertTrue("camera $main still unavailable 5 s after cancellation", watcher.awaitAvailable(5_000))
        }
        assertTrue(root.list()!!.isEmpty())
    }

    @Test
    fun slowOnFrame_doesNotCountAgainstBurstTimeout() = runBlocking<Unit> {
        val delivered = AtomicInteger()
        // 9 frames can be delivered (8 queued plus 1 in hand); at 800 ms each that is longer than the
        // 5.7 s burst timeout, which must bound only the camera side.
        val burst = capturer().capture(CaptureSettings(main, 10, ImageFormat.RAW_SENSOR, persist = false)) { _, _, _ ->
            delivered.incrementAndGet()
            Thread.sleep(800)
        }
        val dropped = burst.manifest.frames.count { it.dropped }
        Log.i(TAG, "slow onFrame: delivered ${delivered.get()}, dropped $dropped")
        assertEquals(10, delivered.get() + dropped)
    }

    @Test
    fun manualBurst_recordsConvergedFlag() = runBlocking<Unit> {
        val minIso = mainCharacteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!.lower
        val burst = capturer().capture(
            CaptureSettings(
                main, 2, ImageFormat.RAW_SENSOR, manual = true, exposureTimeNs = 10_000_000L, iso = minIso,
                extraTagsForManifest = mapOf("converged" to "caller value", "other" to "kept"),
            ),
        )
        val tags = burst.manifest.requested.extraTags
        Log.i(TAG, "manual burst converged=${tags["converged"]}")
        assertTrue("converged was ${tags["converged"]}", tags["converged"] in setOf("true", "false"))
        assertEquals("kept", tags["other"])
    }

    @Test
    fun isSettled_acceptsTerminalStatesAndNulls() {
        val aeOk = listOf(null, CaptureResult.CONTROL_AE_STATE_CONVERGED, CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED, CaptureResult.CONTROL_AE_STATE_LOCKED)
        val awbOk = listOf(null, CaptureResult.CONTROL_AWB_STATE_CONVERGED, CaptureResult.CONTROL_AWB_STATE_LOCKED)
        val afOk = listOf(
            null,
            CaptureResult.CONTROL_AF_STATE_INACTIVE,
            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED,
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
            CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED,
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED,
        )
        for (ae in aeOk) for (awb in awbOk) for (af in afOk) assertTrue("ae=$ae awb=$awb af=$af", isSettled(ae, awb, af))

        val converged = CaptureResult.CONTROL_AE_STATE_CONVERGED
        val awbConverged = CaptureResult.CONTROL_AWB_STATE_CONVERGED
        val afFocused = CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
        for (ae in listOf(CaptureResult.CONTROL_AE_STATE_INACTIVE, CaptureResult.CONTROL_AE_STATE_SEARCHING, CaptureResult.CONTROL_AE_STATE_PRECAPTURE)) {
            assertFalse("ae=$ae", isSettled(ae, awbConverged, afFocused))
        }
        for (awb in listOf(CaptureResult.CONTROL_AWB_STATE_INACTIVE, CaptureResult.CONTROL_AWB_STATE_SEARCHING)) {
            assertFalse("awb=$awb", isSettled(converged, awb, afFocused))
        }
        for (af in listOf(CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN, CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN)) {
            assertFalse("af=$af", isSettled(converged, awbConverged, af))
        }
    }

    @Test
    fun planeLayoutError_acceptsValidLayoutsAndExplainsInvalidOnes() {
        val raw16 = RawStreamSpec(ImageFormat.RAW_SENSOR, 8, 4)
        val raw10 = RawStreamSpec(ImageFormat.RAW10, 8, 4)
        assertNull(planeLayoutError(8, 4, 16, 64, raw16))
        assertNull(planeLayoutError(8, 4, 20, 76, raw16)) // padded rows; last row needs only 16 bytes
        assertNull(planeLayoutError(8, 4, 10, 40, raw10))
        assertEquals("image is 8x2, stream is 8x4", planeLayoutError(8, 2, 16, 64, raw16))
        assertEquals("row stride 14 is less than the 16 bytes of one row", planeLayoutError(8, 4, 14, 64, raw16))
        assertEquals("row stride 8 is less than the 10 bytes of one row", planeLayoutError(8, 4, 8, 40, raw10))
        assertEquals("plane holds 75 bytes, needs 76", planeLayoutError(8, 4, 20, 75, raw16))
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
        val outcome: Any = AvailabilityWatcher(manager, ultrawide).use { watcher ->
            val result = withTimeout(60_000) {
                try {
                    capturer().capture(CaptureSettings(ultrawide, 1, ImageFormat.RAW_SENSOR))
                } catch (e: CameraFailure) {
                    e
                }
            }
            Log.i(TAG, "availability callbacks for hidden ID $ultrawide: unavailable seen=${watcher.unavailableSeen()}, " +
                "any event=${watcher.anyEventSeen()}")
            result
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

    /**
     * Follows CameraManager availability for one camera ID. Unlike reopening the camera (which evicts an earlier open
     * by the same app), "available" proves that every client, this process included, has closed the device.
     */
    private class AvailabilityWatcher(private val manager: CameraManager, private val cameraId: String) :
        CameraManager.AvailabilityCallback(), AutoCloseable {
        private val lock = Object()
        private var available: Boolean? = null
        private var unavailable = false
        private var events = 0

        init {
            manager.registerAvailabilityCallback(Executor { it.run() }, this)
        }

        override fun onCameraAvailable(id: String) = record(id, true)

        override fun onCameraUnavailable(id: String) = record(id, false)

        private fun record(id: String, isAvailable: Boolean) {
            if (id != cameraId) return
            synchronized(lock) {
                available = isAvailable
                if (!isAvailable) unavailable = true
                events++
                lock.notifyAll()
            }
        }

        fun unavailableSeen(): Boolean = synchronized(lock) { unavailable }

        fun anyEventSeen(): Boolean = synchronized(lock) { events > 0 }

        fun awaitUnavailable(timeoutMs: Long): Boolean = await(timeoutMs) { unavailable }

        fun awaitAvailable(timeoutMs: Long): Boolean = await(timeoutMs) { available == true }

        private fun await(timeoutMs: Long, condition: () -> Boolean): Boolean = synchronized(lock) {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (!condition()) {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) return false
                lock.wait(left)
            }
            true
        }

        override fun close() = manager.unregisterAvailabilityCallback(this)
    }

    private companion object {
        const val TAG = "EdgeCam"

        /** How long a test waits for a camera-open that should not happen to show up in availability callbacks. */
        const val QUIET_PERIOD_MS = 500L

        /** Resolved once: probing the hidden IDs logs a line per candidate. */
        val roles: Roles by lazy {
            val context = ApplicationProvider.getApplicationContext<Context>()
            CameraRoles.resolve(CharacteristicsDumper(context.getSystemService(CameraManager::class.java)))
        }
    }
}

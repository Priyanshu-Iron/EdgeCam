package com.edgecam.camera.probe

import android.Manifest
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.edgecam.camera.BurstCapturer
import com.edgecam.camera.CameraRoles
import com.edgecam.camera.CharacteristicsDumper
import com.edgecam.camera.GyroRecorder
import com.edgecam.camera.Roles
import com.edgecam.camera.ThermalMonitor
import com.edgecam.camera.VendorTags
import com.edgecam.camera.probe.tests.InSensorHdrTest
import com.edgecam.camera.probe.tests.LongExposureTest
import com.edgecam.camera.probe.tests.PatchMeter
import com.edgecam.core.BurstStore
import com.edgecam.core.ProfileStore
import com.edgecam.core.TestResult
import com.edgecam.core.verdicts.LongExposureVerdict
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Scene tests run in whatever scene the phone sees, so they assert structure and internal consistency, never a
 * particular verdict. The long exposure test runs once per process and its result is shared by the tests below.
 */
@RunWith(AndroidJUnit4::class)
class DimWallProbeTests {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val gyro = GyroRecorder(context)
    private val thermal = ThermalMonitor(context)
    private lateinit var root: File
    private lateinit var env: ProbeEnvironment

    @Before
    fun setUp() {
        root = File(context.getExternalFilesDir(null), "test_dimwall_${System.nanoTime()}")
        assertTrue(root.mkdirs())
        env = ProbeEnvironment(
            context, dumper, BurstCapturer(context, gyro, thermal, BurstStore(File(root, "bursts"))),
            gyro, thermal, ProfileStore(root),
        )
    }

    @After
    fun tearDown() {
        gyro.stop()
        thermal.stop()
        root.deleteRecursively()
    }

    private fun longExposure(): TestResult = synchronized(DimWallProbeTests) {
        longExposureResult ?: runBlocking { LongExposureTest(env).run(roles.main) {} }
            .also {
                Log.i(TAG, "longExposure: ${it.verdict} ${it.reason} ${it.evidence}")
                longExposureResult = it
            }
    }

    private fun configurationSteps(result: TestResult): Map<String, List<JsonObject>> =
        CONFIGURATIONS.mapNotNull { name ->
            result.evidence[name]?.jsonObject?.get("steps")?.let { steps -> name to steps.jsonArray.map { it.jsonObject } }
        }.toMap()

    @Test(timeout = LONG_TIMEOUT_MS)
    fun longExposure_evidenceHasEveryConfiguration() {
        val result = longExposure()
        val keys = CONFIGURATIONS + listOf("maxWorkingExposureNs", "bestConfiguration", "limitedByScene")
        keys.forEach { assertTrue("missing $it in ${result.evidence}", it in result.evidence) }
        val base = dumper.characteristics(roles.main).get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!.upper
        val max = result.evidence["maxWorkingExposureNs"]!!.jsonPrimitive.longOrNull
        assertNotNull(max)
        assertTrue("maxWorkingExposureNs $max < base $base", max!! >= base)
        assertTrue(result.evidence["bestConfiguration"]!!.jsonPrimitive.content in CONFIGURATIONS)
        val stepsOfA = configurationSteps(result)["A"]
        assertNotNull("configuration A has no steps: ${result.evidence["A"]}", stepsOfA)
        assertTrue(
            "no step of A has all eight fields: $stepsOfA",
            stepsOfA!!.any { step -> STEP_FIELDS.all { it in step } },
        )
        configurationSteps(result).forEach { (name, steps) ->
            steps.forEach { step -> BRACKET_FIELDS.forEach { assertTrue("$name step lacks $it: $step", it in step) } }
            steps.filter { it["reportedNs"]?.jsonPrimitive?.longOrNull != null }.forEach { step ->
                MEASURED_STEP_FIELDS.forEach { assertTrue("$name step lacks $it: $step", it in step) }
            }
        }
        val e = result.evidence["E"]!!.jsonObject
        if ("skipped" !in e) {
            assertTrue("E has no anchor: $e", ("anchorSignalA" in e && "anchorSignalE" in e && "anchorRatio" in e) || "anchorError" in e)
            assertTrue("E has no tag evidence: $e", "tagsAccepted" in e && "tagsEchoed" in e)
        }
    }

    @Test(timeout = LONG_TIMEOUT_MS)
    fun longExposure_continuationIsEvidenceOnly() {
        val result = longExposure()
        val base = dumper.characteristics(roles.main).get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!.upper
        configurationSteps(result).forEach { (name, steps) ->
            val configuration = result.evidence[name]!!.jsonObject
            val working = steps.filter { it["verdict"]?.jsonPrimitive?.contentOrNull == "works" }
                .maxOfOrNull { it["requestedNs"]!!.jsonPrimitive.longOrNull!! } ?: base
            assertEquals("$name maxWorkingExposureNs counts only ladder steps", working, configuration["maxWorkingExposureNs"]!!.jsonPrimitive.longOrNull)
            configuration["beyondFirstFailure"]?.jsonArray?.forEach { entry ->
                val e = entry.jsonObject
                if ("skipped" in e) return@forEach
                STEP_FIELDS.forEach { assertTrue("$name beyondFirstFailure entry lacks $it: $e", it in e) }
                assertTrue("$name beyondFirstFailure entry has no verdict: $e", e["verdict"]?.jsonPrimitive?.contentOrNull != null)
            }
        }
    }

    @Test(timeout = LONG_TIMEOUT_MS)
    fun longExposure_effectiveExposureMatchesSignalRatio() {
        val result = longExposure()
        configurationSteps(result).forEach { (name, steps) ->
            steps.forEach { step ->
                val effective = step["effectiveExposureNs"]?.jsonPrimitive?.doubleOrNull ?: return@forEach
                val ratio = step["signal"]!!.jsonPrimitive.doubleOrNull!! / step["referenceSignal"]!!.jsonPrimitive.doubleOrNull!!
                val reference = step["referenceNs"]!!.jsonPrimitive.longOrNull!!
                assertEquals("$name step $step", reference * ratio, effective, reference * 1e-6)
            }
        }
    }

    @Test(timeout = LONG_TIMEOUT_MS)
    fun longExposure_neverReportsWorksWithoutAScalingSignal() {
        val result = longExposure()
        configurationSteps(result).forEach { (name, steps) ->
            steps.filter { it["verdict"]?.jsonPrimitive?.contentOrNull == "works" }.forEach { step ->
                val ratio = step["signal"]!!.jsonPrimitive.doubleOrNull!! / step["referenceSignal"]!!.jsonPrimitive.doubleOrNull!!
                assertTrue("$name step $step has signal ratio $ratio", ratio in 1.7..2.3)
            }
        }
    }

    @Test(timeout = LONG_TIMEOUT_MS)
    fun longExposure_stepsStopAtFirstNonWorkingStep() {
        val result = longExposure()
        configurationSteps(result).forEach { (name, steps) ->
            val firstNotWorking = steps.indexOfFirst { it["verdict"]?.jsonPrimitive?.contentOrNull != "works" }
            assertTrue(
                "$name continues after a non-working step: $steps",
                firstNotWorking == -1 || firstNotWorking == steps.lastIndex,
            )
        }
    }

    @Test(timeout = HDR_TIMEOUT_MS)
    fun inSensorHdr_evidenceHasBothBaselinesAndFourSettings() = runBlocking<Unit> {
        val result = InSensorHdrTest(env).run(roles.main) {}
        Log.i(TAG, "inSensorHdr: ${result.verdict} ${result.reason} ${result.evidence}")
        val settings = result.evidence["settings"]?.jsonObject
        assertNotNull("no settings in ${result.evidence}", settings)
        assertEquals(4, settings!!.size)
        val settingsRun = settings.values.count { "skipped" !in it.jsonObject }
        val baselines = result.evidence["baselines"]?.jsonArray
        assertNotNull("no baselines in ${result.evidence}", baselines)
        assertEquals("baselines: $baselines", settingsRun + 1, baselines!!.size)
        baselines.forEach { assertTrue("baseline lacks mean or variance: $it", "mean" in it.jsonObject && "variance" in it.jsonObject) }
        settings.forEach { (name, value) ->
            val entry = value.jsonObject
            if ("skipped" in entry) return@forEach
            assertTrue("$name has no verdict: $entry", entry["verdict"]?.jsonPrimitive?.contentOrNull != null)
            assertTrue("$name lacks a mean: $entry", "mean" in entry)
            listOf("baselineMeans", "baselineVariances").forEach { key ->
                assertEquals("$name $key: $entry", 2, entry[key]?.jsonArray?.size)
            }
        }
    }

    @Test(timeout = HDR_TIMEOUT_MS)
    fun patchMeter_signalRisesWithExposure() = runBlocking<Unit> {
        val meter = PatchMeter(env, roles.main)
        val isoRange = dumper.characteristics(roles.main).get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
        // Choose an ISO that puts the 20 ms frame near 200 DN, so the comparison is meaningful in a dim room.
        val probe = meter.signal(meter.read(LONG_NS, isoRange.lower, 1).single())
        val iso = if (probe > 0) (isoRange.lower * 200.0 / probe).toInt().coerceIn(isoRange.lower, isoRange.upper) else isoRange.upper
        // Several frames per exposure, the first discarded, so lighting flicker (large at 5 ms) averages out.
        val shortFrames = meter.read(SHORT_NS, iso, FRAMES_PER_EXPOSURE)
        val longFrames = meter.read(LONG_NS, iso, FRAMES_PER_EXPOSURE)
        (shortFrames + longFrames).forEach { reading ->
            assertEquals(4, reading.planeMeans.size)
            assertTrue("plane means ${reading.planeMeans}", reading.planeMeans.all { it.isFinite() })
            assertEquals(4, reading.blackLevels.size)
        }
        fun describe(frames: List<PatchMeter.Reading>) = frames.map {
            "%.1f DN @ %d ns ISO %s".format(meter.signal(it), it.reportedExposureNs, it.result.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY))
        }
        val shortSignal = shortFrames.drop(1).map { meter.signal(it) }.average()
        val longSignal = longFrames.drop(1).map { meter.signal(it) }.average()
        val saturated = longFrames.drop(1).any { it.planeMeans.max() / it.whiteLevel > LongExposureVerdict.MAX_PATCH_FRACTION }
        Log.i(
            TAG,
            "patchMeter at ISO $iso: 5 ms signal $shortSignal ${describe(shortFrames)}, 20 ms signal $longSignal ${describe(longFrames)}, " +
                "20 ms saturated $saturated",
        )
        if (shortSignal >= 4.0 && !saturated) {
            assertTrue("20 ms signal $longSignal is not above 5 ms signal $shortSignal", longSignal > shortSignal)
        } else {
            assertTrue(shortSignal.isFinite() && longSignal.isFinite())
        }
    }

    @Test
    fun vendorTrySet_rejectsUnknownKeyWithoutThrowing() = runBlocking<Unit> {
        val thread = HandlerThread("DimWallTrySet").also { it.start() }
        val device = openDevice(roles.main, Handler(thread.looper))
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            assertFalse(VendorTags.trySet(builder, "com.edgecam.no.such.tag", Int::class.javaObjectType, 1))
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, 200)
            val request = builder.build()
            assertEquals(200, request.get(CaptureRequest.SENSOR_SENSITIVITY))
        } finally {
            device.close()
            thread.quitSafely()
        }
    }

    private suspend fun openDevice(cameraId: String, handler: Handler): CameraDevice =
        suspendCancellableCoroutine { cont ->
            context.getSystemService(CameraManager::class.java).openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) = cont.resume(camera)

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        if (cont.isActive) cont.resumeWithException(IllegalStateException("camera disconnected"))
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        if (cont.isActive) cont.resumeWithException(IllegalStateException("camera error $error"))
                    }
                },
                handler,
            )
        }

    private companion object {
        const val TAG = "EdgeCam"
        const val LONG_TIMEOUT_MS = 1_800_000L
        const val HDR_TIMEOUT_MS = 300_000L
        const val SHORT_NS = 5_000_000L
        const val LONG_NS = 20_000_000L
        const val FRAMES_PER_EXPOSURE = 4
        val CONFIGURATIONS = listOf("A", "B", "C", "D", "E")
        val STEP_FIELDS = listOf("requestedNs", "reportedNs", "frameGapNs", "signal", "referenceSignal", "iso", "verdict", "reason")
        val BRACKET_FIELDS = listOf("referenceSignalBefore", "referenceSignalAfter", "signalRatio")
        val MEASURED_STEP_FIELDS = listOf("effectiveExposureNs", "timestampsNs", "referenceReportedIso", "referenceFrameDurationNs")

        var longExposureResult: TestResult? = null

        val dumper: CharacteristicsDumper by lazy {
            CharacteristicsDumper(ApplicationProvider.getApplicationContext<Context>().getSystemService(CameraManager::class.java))
        }
        val roles: Roles by lazy { CameraRoles.resolve(dumper) }
    }
}

package com.edgecam.camera.probe

import android.Manifest
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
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
import com.edgecam.camera.probe.tests.HotPixelTest
import com.edgecam.camera.probe.tests.IspProcessingTest
import com.edgecam.core.BurstStore
import com.edgecam.core.CameraProfile
import com.edgecam.core.DeviceProfile
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.TestResult
import com.edgecam.core.ProfileStore
import com.edgecam.core.Verdict
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ISP processing and hot pixel probe tests with auto-confirming setup prompts: the scene is whatever the phone sees,
 * so verdicts may be inconclusive and only structure is asserted, except [isp_litSceneDuringDarkSet_isInconclusive],
 * which needs the phone face-down on the desk, rear cameras up, in room light.
 */
@RunWith(AndroidJUnit4::class)
class DarkFlatProbeTests {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val gyro = GyroRecorder(context)
    private val thermal = ThermalMonitor(context)
    private lateinit var root: File
    private lateinit var env: ProbeEnvironment

    @Before
    fun setUp() {
        root = File(context.getExternalFilesDir(null), "test_darkflat_${System.nanoTime()}")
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

    private fun isosInRange(): Int {
        val range = dumper.characteristics(roles.main).get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
        return ISP_ISOS.count { it in range.lower..range.upper }
    }

    @Test(timeout = ISP_TIMEOUT_MS)
    fun isp_evidenceIsComplete() = runBlocking<Unit> {
        val result = IspProcessingTest(env).run(roles.main) {}
        Log.i(TAG, "rawIsClean: ${result.verdict} ${result.reason} ${result.evidence}")
        val isos = isosInRange()
        val measurements = result.evidence["measurements"]!!.jsonArray
        assertEquals("measurements: $measurements", 4 * isos, measurements.size)
        measurements.forEach { entry ->
            MEASUREMENT_FIELDS.forEach { assertTrue("measurement lacks $it: $entry", it in entry.jsonObject) }
        }
        OTHER_KEYS.forEach { assertTrue("missing $it in ${result.evidence}", it in result.evidence) }
        assertEquals(isos, result.evidence["darkBursts"]!!.jsonArray.size)
        assertEquals(isos, result.evidence["flatBursts"]!!.jsonArray.size)
    }

    /** Run with the lens uncovered in room light (phone face-down on the desk, rear cameras up). */
    @Test(timeout = ISP_TIMEOUT_MS)
    fun isp_litSceneDuringDarkSet_isInconclusive() = runBlocking<Unit> {
        val result = IspProcessingTest(env).run(roles.main) {}
        Log.i(TAG, "rawIsClean (lit): ${result.verdict} ${result.reason}")
        assertEquals(Verdict.INCONCLUSIVE, result.verdict)
        assertEquals("dark frames are not dark", result.reason)
    }

    @Test(timeout = HOT_PIXEL_TIMEOUT_MS)
    fun hotPixel_evidenceIsComplete() = runBlocking<Unit> {
        val result = HotPixelTest(env).run(roles.main) {}
        Log.i(TAG, "halHotPixelCorrection: ${result.verdict} ${result.reason} ${result.evidence}")
        HOT_PIXEL_KEYS.forEach { assertTrue("missing $it in ${result.evidence}", it in result.evidence) }
        val off = result.evidence["offCount"]!!.jsonPrimitive.longOrNull
        val on = result.evidence["onCount"]!!.jsonPrimitive.longOrNull
        assertTrue("offCount $off", off != null && off >= 0)
        assertTrue("onCount $on", on != null && on >= 0)
        assertEquals(2, result.evidence["bursts"]!!.jsonArray.size)
    }

    /**
     * The probe run's conditions: a saved long exposure result whose best configuration is E (the stock Pro-mode
     * route) at about 2 s. The hot pixel bursts then use E's request extras; every frame must come with its metadata.
     */
    @Test(timeout = HOT_PIXEL_TIMEOUT_MS)
    fun hotPixel_withStockProConfiguration_hasEveryFramesMetadata() = runBlocking<Unit> {
        // Beyond the advertised maximum: configuration E's vendor route is what reaches it.
        val exposureNs = SAVED_LONG_EXPOSURE_NS
        env.profiles.save(
            DeviceProfile(
                generatedAt = "test", appVersion = "test", model = "test", buildFingerprint = "test", apiLevel = 0,
                cameras = mapOf(
                    roles.main to CameraProfile(
                        advertised = JsonObject(emptyMap()),
                        tests = mapOf(
                            ProbeTestNames.LONG_EXPOSURE to TestResult(
                                Verdict.WORKS,
                                reason = "test",
                                evidence = JsonObject(
                                    mapOf("maxWorkingExposureNs" to JsonPrimitive(exposureNs), "bestConfiguration" to JsonPrimitive("E")),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val result = HotPixelTest(env).run(roles.main) {}
        Log.i(TAG, "halHotPixelCorrection (configuration E): ${result.verdict} ${result.reason} ${result.evidence}")
        HOT_PIXEL_KEYS.forEach { assertTrue("missing $it in ${result.verdict} ${result.reason} ${result.evidence}", it in result.evidence) }
        assertEquals(exposureNs, result.evidence["exposureNs"]!!.jsonPrimitive.longOrNull)
        assertEquals(2, result.evidence["bursts"]!!.jsonArray.size)
    }

    private companion object {
        const val TAG = "EdgeCam"
        /** The longest working exposure the probe run on this phone saved (configuration E). */
        const val SAVED_LONG_EXPOSURE_NS = 1_999_888_448L
        const val ISP_TIMEOUT_MS = 900_000L
        const val HOT_PIXEL_TIMEOUT_MS = 600_000L
        val ISP_ISOS = listOf(100, 400, 1600, 6400, 12800, 25600)
        val MEASUREMENT_FIELDS = listOf("iso", "plane", "darkSignalDn", "varianceRatio", "corrH", "corrV", "emptyBinShare", "clippedBelowBlack")
        val OTHER_KEYS = listOf(
            "denoisedIsos", "sharpenedIsos", "clippedIsos", "digitalGainFromIso", "cornerToCentreRatio", "shadingApplied",
            "blackLevelOffsetDn", "darkBursts", "flatBursts",
        )
        val HOT_PIXEL_KEYS = listOf("offCount", "onCount", "darkSignalDn", "exposureNs", "iso", "finding", "bursts")

        val dumper: CharacteristicsDumper by lazy {
            CharacteristicsDumper(ApplicationProvider.getApplicationContext<Context>().getSystemService(CameraManager::class.java))
        }
        val roles: Roles by lazy { CameraRoles.resolve(dumper) }
    }
}

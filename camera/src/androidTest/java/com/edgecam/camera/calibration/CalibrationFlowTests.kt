package com.edgecam.camera.calibration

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
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.camera.probe.tests.TagRecorder
import com.edgecam.core.BurstManifestJson
import com.edgecam.core.BurstStore
import com.edgecam.core.CameraProfile
import com.edgecam.core.DeviceProfile
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.ProfileStore
import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import com.edgecam.core.calibration.CalibrationPlan
import com.edgecam.core.calibration.CalibrationRunJson
import com.edgecam.core.calibration.CalibrationRunStore
import com.edgecam.core.calibration.CalibrationSetRecord
import com.edgecam.core.calibration.ExposureRoute
import com.edgecam.core.calibration.PlannedSet
import com.edgecam.core.calibration.SetKind
import com.edgecam.core.calibration.SetStatus
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Each flow with auto-confirmed prompts; the scene is whatever the phone sees. Each test uses its own run and deletes it. */
@RunWith(AndroidJUnit4::class)
class CalibrationFlowTests {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val gyro = GyroRecorder(context)
    private val thermal = ThermalMonitor(context)
    private lateinit var root: File
    private lateinit var run: CalibrationRunStore
    private lateinit var env: ProbeEnvironment

    @Before
    fun setUp() {
        root = File(context.filesDir, "test_calibration_${System.nanoTime()}")
        assertTrue(root.mkdirs())
        run = CalibrationRunStore.create(File(root, "runs"), LocalDateTime.now(), roles.main, "test", "test", "test")
        // The capturer's own store points elsewhere: forRun must replace it.
        val base = ProbeEnvironment(
            context, dumper, BurstCapturer(context, gyro, thermal, BurstStore(File(root, "elsewhere"))),
            gyro, thermal, ProfileStore(root),
        )
        env = CalibrationSteps.forRun(base, run)
    }

    @After
    fun tearDown() {
        gyro.stop()
        thermal.stop()
        root.deleteRecursively()
    }

    private val isoRange get() = dumper.characteristics(roles.main).get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
    private val standardMaxNs get() = dumper.characteristics(roles.main).get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!.upper

    /** The longest working exposure and route this phone's probe run saved (device_profile.json, longExposure evidence). */
    private fun saveRealLongExposureProfile() {
        env.profiles.save(
            DeviceProfile(
                generatedAt = "test", appVersion = "test", model = "test", buildFingerprint = "test", apiLevel = 0,
                cameras = mapOf(
                    roles.main to CameraProfile(
                        advertised = JsonObject(emptyMap()),
                        tests = mapOf(
                            ProbeTestNames.LONG_EXPOSURE to TestResult(
                                Verdict.WORKS, reason = "test",
                                evidence = JsonObject(
                                    mapOf(
                                        "maxWorkingExposureNs" to JsonPrimitive(SAVED_LONG_EXPOSURE_NS),
                                        "bestConfiguration" to JsonPrimitive("E"),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
    }

    private fun burstFolders(): List<File> = run.burstsDir.listFiles { f -> f.isDirectory }.orEmpty().toList()

    /** The set's folder exists under the run's bursts and holds framesSaved DNGs and a burst.json; or it failed with a reason. */
    private fun assertSetOnDisk(set: CalibrationSetRecord) {
        if (set.status == SetStatus.FAILED) {
            assertNotNull("failed set without reason: $set", set.reason)
            return
        }
        val folder = File(run.burstsDir, assertNotNull_(set.folder, "no folder: $set"))
        assertTrue("missing $folder", folder.isDirectory)
        assertTrue("no burst.json in $folder", File(folder, "burst.json").isFile)
        val dngs = folder.listFiles { f -> f.name.endsWith(".dng") }.orEmpty().size
        assertEquals("DNGs in $folder for $set", set.framesSaved, dngs)
    }

    private fun <T> assertNotNull_(value: T?, message: String): T {
        assertNotNull(message, value)
        return value!!
    }

    @Test(timeout = 600_000L)
    fun darkNoise_evidenceListsEveryIso() = runBlocking<Unit> {
        val isos = CalibrationPlan.isos(CalibrationPlan.NOISE_ISOS, isoRange.lower, isoRange.upper).take(2)
        val step = DarkNoiseStep(env, run, isoOverride = isos)
        assertEquals(CalibrationSteps.DARK_NOISE, step.name)
        val result = step.run(roles.main) {}
        Log.i(TAG, "darkNoise: ${result.verdict} ${result.reason} ${result.evidence}")
        val sets = CalibrationRunJson.sets(result)
        if (result.reason == "dark frames are not dark") {
            assertEquals(Verdict.INCONCLUSIVE, result.verdict)
            assertEquals(0, sets.size)
            assertTrue("burst folders ${burstFolders()}", burstFolders().isEmpty())
            assertNotNull(result.evidence["darkSignalDn"])
        } else {
            assertEquals(2, sets.size)
            assertEquals(isos, sets.map { it.iso })
            sets.forEach { assertEquals(SetKind.DARK, it.kind); assertSetOnDisk(it) }
        }
        listOf("isoRange", "standardMaxNs", "longestWorkingNs", "vendorRouteE").forEach { assertTrue("missing $it", it in result.evidence) }
        assertEquals("not probed", result.evidence["longExposure"]?.jsonPrimitive?.content)
    }

    @Test(timeout = 900_000L)
    fun darkLadder_usesVendorRouteAboveStandardMax() = runBlocking<Unit> {
        saveRealLongExposureProfile()
        // darkCheck off: the room may be lit, and this test is about routes and bursts, not darkness.
        val step = DarkLadderStep(env, run, isoOverride = listOf(1600), darkCheck = false)
        assertEquals(CalibrationSteps.DARK_LADDER, step.name)
        val result = step.run(roles.main) {}
        Log.i(TAG, "darkLadder: ${result.verdict} ${result.reason} ${result.evidence}")
        val sets = CalibrationRunJson.sets(result)
        assertTrue("sets $sets", sets.isNotEmpty())
        assertEquals(SAVED_LONG_EXPOSURE_NS, result.evidence["longestWorkingNs"]!!.jsonPrimitive.longOrNull)
        sets.forEach { set ->
            assertSetOnDisk(set)
            val expected = if (set.exposureNs > standardMaxNs) ExposureRoute.VENDOR_E else ExposureRoute.STANDARD
            assertEquals("route of $set", expected, set.route)
            val folder = File(run.burstsDir, set.folder ?: return@forEach)
            val manifest = BurstManifestJson.decode(File(folder, "burst.json").readText())
            val tags = manifest.requested.extraTags
            assertEquals(if (expected == ExposureRoute.VENDOR_E) "E" else "standard", tags["route"])
            assertEquals(if (expected == ExposureRoute.VENDOR_E) "E" else "none", tags["configuration"])
            assertTrue("setKind in $tags", tags["setKind"] in setOf("ladder", "darkHq"))
            if (expected == ExposureRoute.VENDOR_E) {
                assertEquals("route-E set $set", SetStatus.OK, set.status)
                assertEquals(6, set.framesSaved)
            }
        }
        assertTrue("some route-E set", sets.any { it.route == ExposureRoute.VENDOR_E })
        val hq = sets.single { it.kind == SetKind.DARK_HQ }
        assertEquals(2, hq.hotPixelMode)
        assertEquals(SAVED_LONG_EXPOSURE_NS, hq.exposureNs)
    }

    @Test
    fun captureSettings_routeEHasFourInFlight_standardHasTheDefault() {
        val e = PlannedSet(SetKind.LADDER, 1600, SAVED_LONG_EXPOSURE_NS, ExposureRoute.VENDOR_E, 6)
        val s = PlannedSet(SetKind.LADDER, 1600, 100_000_000L, ExposureRoute.STANDARD, 6)
        assertEquals(4, setCaptureSettings(roles.main, 32, e, SAVED_LONG_EXPOSURE_NS, standardMaxNs, TagRecorder()).maxRequestsInFlight)
        assertNull(setCaptureSettings(roles.main, 32, s, 100_000_000L, standardMaxNs, TagRecorder()).maxRequestsInFlight)
    }

    @Test(timeout = 900_000L)
    fun flatField_recordsMeteredLevels() = runBlocking<Unit> {
        saveRealLongExposureProfile()
        val step = FlatFieldStep(env, run, isoOverride = listOf(1600))
        assertEquals(CalibrationSteps.FLAT_FIELD, step.name)
        val result = step.run(roles.main) {}
        Log.i(TAG, "flatField: ${result.verdict} ${result.reason} ${result.evidence}")
        val sets = CalibrationRunJson.sets(result)
        assertEquals(3, sets.size)
        assertEquals(CalibrationPlan.FLAT_LEVELS, sets.map { it.targetFraction })
        sets.forEach { set ->
            assertEquals(SetKind.FLAT, set.kind)
            assertNotNull("measuredFraction of $set", set.measuredFraction)
            assertTrue("status of $set", set.status in setOf(SetStatus.OK, SetStatus.OUT_OF_RANGE, SetStatus.PARTIAL, SetStatus.FAILED))
            val expected = if (set.exposureNs > standardMaxNs) ExposureRoute.VENDOR_E else ExposureRoute.STANDARD
            assertEquals("route of $set", expected, set.route)
            assertSetOnDisk(set)
        }
    }

    @Test
    fun insufficientSpace_refusesBeforeCapture() = runBlocking<Unit> {
        val step = DarkNoiseStep(env, run, burstStore = BurstStore(run.burstsDir) { 1L })
        var prompted = false
        val result = step.run(roles.main) { prompted = true }
        assertEquals(Verdict.DOES_NOT_WORK, result.verdict)
        val needed = result.evidence["neededBytes"]?.jsonPrimitive?.longOrNull
        assertTrue("neededBytes $needed", needed != null && needed > 1)
        assertTrue("burst folders ${burstFolders()}", burstFolders().isEmpty())
        assertTrue("prompted before refusing", !prompted)
    }

    @Test
    fun forSession_buildsTheNamedSteps() {
        val dark = CalibrationSteps.forSession(env, run, CalibrationSteps.DARK_SESSION)
        assertEquals(listOf(CalibrationSteps.DARK_NOISE, CalibrationSteps.DARK_LADDER), dark.map { it.name })
        assertEquals(listOf(CalibrationSteps.FLAT_FIELD), CalibrationSteps.forSession(env, run, CalibrationSteps.FLAT_SESSION).map { it.name })
    }

    private companion object {
        const val TAG = "EdgeCam"
        const val SAVED_LONG_EXPOSURE_NS = 1_999_888_448L
        val dumper: CharacteristicsDumper by lazy {
            CharacteristicsDumper(ApplicationProvider.getApplicationContext<Context>().getSystemService(CameraManager::class.java))
        }
        val roles: Roles by lazy { CameraRoles.resolve(dumper) }
    }
}

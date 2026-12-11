package com.edgecam.camera.probe

import android.Manifest
import android.content.Context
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
import com.edgecam.camera.probe.tests.FullResRawTest
import com.edgecam.camera.probe.tests.OisCaptureTest
import com.edgecam.core.BurstManifestJson
import com.edgecam.core.BurstStore
import com.edgecam.core.CameraProfile
import com.edgecam.core.DeviceProfile
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.ProfileStore
import com.edgecam.core.Verdict
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Capture tests whose verdicts come from the PC. The scene is whatever the phone sees (the OIS test wants it
 * hand-held), so only structure is asserted. Setup prompts are confirmed automatically.
 */
@RunWith(AndroidJUnit4::class)
class PcAnalysedProbeTests {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val gyro = GyroRecorder(context)
    private val thermal = ThermalMonitor(context)
    private lateinit var root: File
    private lateinit var env: ProbeEnvironment

    private val bursts get() = File(root, "bursts")

    @Before
    fun setUp() {
        root = File(context.getExternalFilesDir(null), "test_pcanalysed_${System.nanoTime()}")
        assertTrue(root.mkdirs())
        val profiles = ProfileStore(root)
        // The full-resolution test saves a second result, which needs a profile with this camera in it.
        profiles.save(
            DeviceProfile(
                generatedAt = "test", appVersion = "test", model = "test", buildFingerprint = "test", apiLevel = 0,
                cameras = mapOf(roles.main to CameraProfile(advertised = JsonObject(emptyMap()))),
            ),
        )
        env = ProbeEnvironment(context, dumper, BurstCapturer(context, gyro, thermal, BurstStore(bursts)), gyro, thermal, profiles)
    }

    @After
    fun tearDown() {
        gyro.stop()
        thermal.stop()
        root.deleteRecursively()
    }

    @Test(timeout = FULL_RES_TIMEOUT_MS)
    fun fullResRaw_recordsEveryAttemptWithACode() = runBlocking<Unit> {
        val result = FullResRawTest(env).run(roles.main) {}
        Log.i(TAG, "fullResRaw: ${result.verdict} ${result.reason} ${result.evidence}")
        val attempts = result.evidence["attempts"]!!.jsonArray
        if (result.reason != NO_LARGER_SIZE) assertTrue("no attempts recorded: ${result.evidence}", attempts.isNotEmpty())
        attempts.map { it.jsonObject }.filter { it["verdict"]!!.jsonPrimitive.content != "works" }.forEach {
            assertTrue("failed attempt without a reason: $it", it["reason"] != JsonNull && it["reason"] != null)
            assertTrue("failed attempt without an errorCode key: $it", "errorCode" in it)
        }
        val detail = env.profiles.load()!!.cameras.getValue(roles.main).tests[ProbeTestNames.FULL_RES_RAW_DETAIL]
        if (result.verdict == Verdict.WORKS) {
            listOf("fullResBurst", "binnedBurst").forEach { key ->
                val folder = File(bursts, result.evidence[key]!!.jsonPrimitive.content)
                assertTrue("$key $folder is missing", folder.isDirectory)
            }
            assertNotNull("fullResRawDetail was not saved", detail)
            assertEquals(Verdict.INCONCLUSIVE, detail!!.verdict)
            assertEquals("awaiting PC analysis", detail.reason)
            assertEquals(result.evidence["fullResBurst"], detail.evidence["fullResBurst"])
            assertEquals(result.evidence["binnedBurst"], detail.evidence["binnedBurst"])
        } else {
            assertEquals("fullResRawDetail saved without a working stream", null, detail)
        }
    }

    /** Hold the phone as for a photo, aimed at a textured subject at least 2 m away, until the test finishes. */
    @Test(timeout = OIS_TIMEOUT_MS)
    fun ois_writesSixBurstsAndFocalLength() = runBlocking<Unit> {
        val result = OisCaptureTest(env).run(roles.main) {}
        Log.i(TAG, "ois: ${result.verdict} ${result.reason} ${result.evidence}")
        listOf("default", "oisOnRequested").forEach { key ->
            val folders = (result.evidence[key] as JsonArray).map { it.jsonPrimitive.content }
            assertEquals("$key: $folders", 3, folders.size)
            folders.forEach { name ->
                val folder = File(bursts, name)
                assertTrue("$key $folder is missing", folder.isDirectory)
                val manifest = BurstManifestJson.decode(File(folder, "burst.json").readText())
                assertEquals("$key $name frames", 30, manifest.frames.size)
                assertTrue("$key $name has no gyro samples", manifest.gyro.isNotEmpty())
                assertEquals(key, manifest.requested.extraTags["oisConfig"])
            }
        }
        val focalLengthPx = result.evidence["focalLengthPx"]!!.jsonPrimitive.content.toDouble()
        assertTrue("focalLengthPx $focalLengthPx", focalLengthPx > 0)
        assertEquals(Verdict.INCONCLUSIVE, result.verdict)
        assertEquals("awaiting PC analysis", result.reason)
    }

    private companion object {
        const val TAG = "EdgeCam"
        const val NO_LARGER_SIZE = "no larger RAW size listed"
        const val FULL_RES_TIMEOUT_MS = 180_000L
        const val OIS_TIMEOUT_MS = 180_000L

        val dumper: CharacteristicsDumper by lazy {
            CharacteristicsDumper(ApplicationProvider.getApplicationContext<Context>().getSystemService(CameraManager::class.java))
        }
        val roles: Roles by lazy { CameraRoles.resolve(dumper) }
    }
}

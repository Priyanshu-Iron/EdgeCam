package com.edgecam.camera.probe

import android.Manifest
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.edgecam.camera.BurstCapturer
import com.edgecam.camera.CameraRoles
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.CharacteristicsDumper
import com.edgecam.camera.GyroRecorder
import com.edgecam.camera.Roles
import com.edgecam.camera.ThermalMonitor
import com.edgecam.camera.probe.tests.BurstRateTest
import com.edgecam.camera.probe.tests.ClockCheckTest
import com.edgecam.camera.probe.tests.TemperatureAccessTest
import com.edgecam.core.BurstStore
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.ProfileStore
import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoSceneProbeTests {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val gyro = GyroRecorder(context)
    private val thermal = ThermalMonitor(context)
    private lateinit var root: File
    private lateinit var env: ProbeEnvironment

    @Before
    fun setUp() {
        root = File(context.getExternalFilesDir(null), "test_probe_${System.nanoTime()}")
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

    private suspend fun run(test: com.edgecam.core.probe.ProbeTest, cameraId: String = roles.main): TestResult =
        test.run(cameraId) {}

    @Test
    fun burstRate_reportsAllFourConfigurations() = runBlocking<Unit> {
        val result = run(BurstRateTest(env))
        val keys = listOf("raw16", "raw16Preview", "raw10", "raw10Preview")
        keys.forEach { assertTrue("missing $it in ${result.evidence}", it in result.evidence) }
        assertTrue(result.evidence["defaultFormat"]!!.jsonPrimitive.content in setOf("RAW16", "RAW10"))
        keys.forEach { key ->
            val entry = result.evidence[key]!!.jsonObject
            if ("skipped" in entry) {
                assertEquals("format not advertised", entry["skipped"]!!.jsonPrimitive.content)
            } else {
                val fps = entry["fps"]?.jsonPrimitive?.doubleOrNull
                assertNotNull("no fps in $key: $entry", fps)
                assertTrue("fps ${fps} in $key", fps!! > 0)
            }
        }
    }

    @Test
    fun burstRate_fastPathDeliversAllTimestampsWithoutPixels() = runBlocking<Unit> {
        val burst = env.capturer.capture(
            CaptureSettings(roles.main, 30, ImageFormat.RAW_SENSOR, persist = false, withPreview = false),
        )
        val timestamps = burst.manifest.frames.map { it.sensorTimestampNs }
        assertEquals(30, timestamps.size)
        assertTrue("timestamps $timestamps", timestamps.zipWithNext().all { (a, b) -> b > a })
        assertNull(burst.folder)
    }

    @Test
    fun temperatureAccess_reportsEverySource() = runBlocking<Unit> {
        val result = run(TemperatureAccessTest(env))
        val sources = listOf("thermalStatus", "thermalHeadroom", "battery", "hardwareProperties", "sysfsThermal", "vendorResultTag")
        sources.forEach { assertTrue("missing $it in ${result.evidence}", it in result.evidence) }
        assertEquals(Verdict.WORKS, result.verdict)
    }

    @Test
    fun temperatureAccess_unavailableSourcesCarryAnError() = runBlocking<Unit> {
        val result = run(TemperatureAccessTest(env))
        val unavailable = result.evidence.filter { (_, v) -> v is JsonObject && v["available"]?.jsonPrimitive?.booleanOrNull == false }
        unavailable.forEach { (name, v) ->
            val error = v.jsonObject["error"]
            assertTrue("$name has no error: $v", error != null && error is JsonPrimitive && error.contentOrNull != null)
        }
    }

    @Test
    fun clockCheck_reportsBothDeltas() = runBlocking<Unit> {
        val result = run(ClockCheckTest(env))
        assertTrue("cameraMinusNowNs" in result.evidence)
        assertTrue("gyroMinusNowNs" in result.evidence)
        assertNotEquals(Verdict.INCONCLUSIVE, result.verdict)
    }

    @Test
    fun clockCheck_deltasAreSmall() = runBlocking<Unit> {
        val result = run(ClockCheckTest(env))
        val camera = result.evidence["cameraMinusNowNs"]!!.jsonPrimitive.content.toLong()
        val gyroDelta = result.evidence["gyroMinusNowNs"]!!.jsonPrimitive.content.toLong()
        assertTrue("camera delta $camera ns", kotlin.math.abs(camera) <= 1_000_000_000L)
        assertTrue("gyro delta $gyroDelta ns", kotlin.math.abs(gyroDelta) <= 1_000_000_000L)
    }

    @Test
    fun forCamera_ultrawideGetsReducedList() {
        val r = roles
        val main = ProbeTests.forCamera(env, r.main, r).map { it.name }
        assertEquals(
            listOf(
                ProbeTestNames.CLOCK_CHECK, ProbeTestNames.TEMPERATURE_ACCESS, ProbeTestNames.BURST_RATE,
                ProbeTestNames.LONG_EXPOSURE, ProbeTestNames.IN_SENSOR_HDR,
                ProbeTestNames.RAW_IS_CLEAN, ProbeTestNames.HAL_HOT_PIXEL, ProbeTestNames.FULL_RES_RAW, ProbeTestNames.OIS,
            ),
            main,
        )
        val ultrawide = r.ultrawide
        assertNotNull(ultrawide)
        assertEquals(
            listOf(ProbeTestNames.CLOCK_CHECK, ProbeTestNames.BURST_RATE, ProbeTestNames.LONG_EXPOSURE),
            ProbeTests.forCamera(env, ultrawide!!, r).map { it.name },
        )
        val other = "no-such-camera"
        assertTrue(ProbeTests.forCamera(env, other, r).isEmpty())
    }

    private companion object {
        val dumper: CharacteristicsDumper by lazy {
            CharacteristicsDumper(ApplicationProvider.getApplicationContext<Context>().getSystemService(CameraManager::class.java))
        }
        val roles: Roles by lazy { CameraRoles.resolve(dumper) }
    }
}

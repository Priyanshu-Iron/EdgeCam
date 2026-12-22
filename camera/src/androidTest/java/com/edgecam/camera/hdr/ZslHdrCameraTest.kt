package com.edgecam.camera.hdr

import android.Manifest
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.edgecam.camera.BurstCapturer
import com.edgecam.camera.CameraRoles
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.CharacteristicsDumper
import com.edgecam.camera.Roles
import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.FramePool
import com.edgecam.core.hdr.HdrSettings
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Runs on the phone in Task 15 (main camera, no scene requirements). */
@RunWith(AndroidJUnit4::class)
class ZslHdrCameraTest {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(CameraManager::class.java)
    private val main = roles.main
    private val characteristics = manager.getCameraCharacteristics(main)
    private val rawSize = BurstCapturer.streamSize(characteristics, CaptureSettings(main, 1, ImageFormat.RAW_SENSOR))
    private val settings = HdrSettings()
    private val pool = FramePool(settings.baseFrames + settings.baseFrames + 1, rawSize.width * rawSize.height * 2)
    private lateinit var texture: SurfaceTexture
    private lateinit var surface: Surface
    private lateinit var camera: ZslHdrCamera

    @Before
    fun setUp() {
        val preview = ZslSession.previewSize(characteristics)
        texture = SurfaceTexture(0).apply { setDefaultBufferSize(preview.width, preview.height) }
        surface = Surface(texture)
        camera = ZslHdrCamera(context, pool)
    }

    @After
    fun tearDown() {
        camera.close()
        surface.release()
        texture.release()
    }

    private suspend fun openAndFill(minRing: Int) {
        camera.open(main, surface, settings)
        withTimeout(2_000) { camera.state.first { it is HdrCameraState.Previewing } }
        withTimeout(2_000) { while (camera.ringSize() < minRing) delay(20) }
    }

    @Test
    fun ringFillsAndReportsRate() = runBlocking {
        openAndFill(3)
        delay(500)
        val previewing = camera.state.value as HdrCameraState.Previewing
        Log.i("EdgeCamM3", "ringFps=${previewing.ringFps}")
        assertTrue("ringFps ${previewing.ringFps}", previewing.ringFps > 0)
    }

    @Test
    fun shotHasMatchingBaseFramesAndLongFrame() = runBlocking {
        openAndFill(1)
        val start = (camera.state.value as HdrCameraState.Previewing).plan
        val forced = start.copy(
            base = ExposurePart(5_000_000, 400),
            long = ExposurePart(20_000_000, 400),
            longFrameDurationNs = maxOf(start.frameDurationNs, 20_000_000),
        )
        camera.forcePlan(forced)
        // Let the ring refill with frames at the forced exposure.
        withTimeout(3_000) {
            while (camera.ringSize() < settings.baseFrames) delay(20)
            delay(500)
        }
        val freeBefore = pool.free
        val pressed = SystemClock.elapsedRealtimeNanos()
        val shot = camera.shoot(0)
        val waitMs = (SystemClock.elapsedRealtimeNanos() - pressed) / 1_000_000
        Log.i("EdgeCamM3", "shootWaitMs=$waitMs")
        try {
            val base = shot.frames.filter { it.payload.entry.bracketRole == "base" }
            assertTrue("base frames ${base.size}", base.size in 3..settings.baseFrames)
            val exposures = base.map { it.entry.exposureNs }
            assertTrue("base exposures $exposures", exposures.all { abs(it - exposures[0]) <= 0.01 * exposures[0] })
            if ("long frame did not arrive" in shot.warnings) fail("long frame did not arrive (waited $waitMs ms)")
            val long = shot.frames.last()
            assertEquals("long", shot.manifest.frames.last().bracketRole)
            val ratio = long.entry.exposureNs.toDouble() * long.entry.iso / (base[0].entry.exposureNs.toDouble() * base[0].entry.iso)
            assertTrue("long/base exposure ratio $ratio", ratio >= 1.5)
            assertEquals(shot.frames.size, shot.manifest.frames.size)
        } finally {
            shot.release()
        }
        assertTrue("pool free ${pool.free} after release, ${freeBefore} before", pool.free >= freeBefore)
        withTimeout(3_000) {
            while (camera.ringSize() < settings.baseFrames) delay(20)
        }
        // Image and result delivery can be two frames apart. Wait for the callbacks to catch up,
        // then check for leaks deterministically after stopping the session.
        withTimeout(2000) {
            while (abs(pool.free - (pool.capacity - camera.ringSize())) > 1) delay(10)
        }
        camera.close()
        assertEquals(pool.capacity, pool.free)

    }

    @Test
    fun neverSetsOis() = runBlocking {
        openAndFill(1)
        val start = (camera.state.value as HdrCameraState.Previewing).plan
        camera.forcePlan(start.copy(long = ExposurePart(start.base.exposureNs * 2, start.base.iso), longFrameDurationNs = start.frameDurationNs * 2))
        withTimeout(3_000) { while (camera.ringSize() < 3) delay(20) }
        camera.shoot(0).release()
        val keys = camera.requestKeys()
        assertTrue("requests built: ${keys.size}", keys.size >= 3) // initial repeating, forced repeating, long
        assertNotNull(keys.firstOrNull { "android.sensor.exposureTime" in it })
        for (k in keys) assertTrue("OIS key set: $k", "android.lens.opticalStabilizationMode" !in k)
    }

    @Test
    fun nightLocksExposureAndRestoresPreview() = runBlocking {
        camera = ZslHdrCamera(context, pool, nightSettings = com.edgecam.core.night.NightSettings())
        camera.open(main, surface, settings)
        val preview = withTimeout(5000) { camera.state.first { it is HdrCameraState.NightPreview } } as HdrCameraState.NightPreview
        Log.i("EdgeCamM4", "metered ${preview.plan}")
        camera.forceNightPlan(preview.plan.copy(frame = ExposurePart(100_000_000L, 800), frames = 5,
            frameDurationNs = 100_000_000L, captureNs = 500_000_000L))
        val shot = camera.shoot(0)
        try {
            assertEquals(5, shot.frames.size)
            val focus = shot.frames.first().payload.entry.focusDistanceDioptres
            shot.frames.forEach {
                assertTrue(abs(it.entry.exposureNs - 100_000_000L) <= 1_000_000L)
                assertEquals(800, it.entry.iso)
                assertNotNull(it.payload.entry.lensAperture)
                assertEquals(0, it.payload.result.get(android.hardware.camera2.CaptureResult.CONTROL_AF_MODE))
                assertEquals(requireNotNull(focus), requireNotNull(it.payload.entry.focusDistanceDioptres), 0.001f)
            }
            assertTrue(shot.frames.zipWithNext().all { (a, b) -> b.entry.timestampNs - a.entry.timestampNs >= 99_000_000L })
            assertTrue(shot.manifest.gyro.first().timestampNs <= shot.frames.first().entry.timestampNs)
            assertTrue(shot.manifest.gyro.last().timestampNs >= shot.frames.last().entry.timestampNs + shot.frames.last().entry.exposureNs)
            assertTrue(camera.requestKeys().flatten().none {
                it == "android.lens.opticalStabilizationMode" || it.startsWith("com.lenovo") || it.startsWith("org.codeaurora")
            })
            Log.i("EdgeCamM4", "night frames=${shot.frames.size} waitMs=${(shot.framesReadyNs - shot.shutterNs) / 1_000_000}")
        } finally {
            shot.release()
        }
        withTimeout(3000) { while (!camera.shutterReady.value || camera.ringSize() != 1) delay(20) }
        camera.close()
        assertEquals(pool.capacity, pool.free)
    }

    private companion object {
        val roles: Roles by lazy {
            val context = ApplicationProvider.getApplicationContext<Context>()
            CameraRoles.resolve(CharacteristicsDumper(context.getSystemService(CameraManager::class.java)))
        }
    }
}

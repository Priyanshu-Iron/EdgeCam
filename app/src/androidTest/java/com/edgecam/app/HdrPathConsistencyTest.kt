package com.edgecam.app

import android.Manifest
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraManager
import android.util.Log
import android.view.Surface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.edgecam.app.camera.CameraViewModel
import com.edgecam.camera.CameraRoles
import com.edgecam.camera.CharacteristicsDumper
import com.edgecam.camera.hdr.HdrBurstWriter
import com.edgecam.camera.hdr.HdrCameraState
import com.edgecam.camera.hdr.ZslHdrCamera
import com.edgecam.core.BurstManifestJson
import com.edgecam.core.BurstStore
import com.edgecam.core.color.DngColor
import com.edgecam.core.hdr.FramePool
import com.edgecam.core.hdr.HdrSettings
import com.edgecam.pipelinejni.PipelineJobs
import java.io.File
import java.time.LocalDateTime
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * D23 / spec 12: the in-memory and burst-folder paths give the pipeline the same input. Runs on the phone in Task 15:
 * opens the main camera, shoots once with bracketing, writes the shot with HdrBurstWriter, then prepares the same shot
 * both ways and compares the native inputSummaryJson (frames, long frames, size, CFA, every colour field; matrices
 * within 1e-6).
 */
@RunWith(AndroidJUnit4::class)
class HdrPathConsistencyTest {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(CameraManager::class.java)
    private val main = CameraRoles.resolve(CharacteristicsDumper(manager)).main
    private val characteristics = manager.getCameraCharacteristics(main)
    private val settings = HdrSettings(bracket = true)
    private lateinit var pool: FramePool
    private lateinit var texture: SurfaceTexture
    private lateinit var surface: Surface
    private lateinit var camera: ZslHdrCamera
    private lateinit var root: File

    @Before
    fun setUp() {
        val raw = checkNotNull(CameraViewModel.rawSize(characteristics)) { "main camera has no RAW stream" }
        pool = FramePool(2 * settings.baseFrames + 1, raw.width * raw.height * 2)
        val preview = CameraViewModel.previewSize(characteristics)
        texture = SurfaceTexture(0).apply { setDefaultBufferSize(preview.width, preview.height) }
        surface = Surface(texture)
        camera = ZslHdrCamera(context, pool)
        root = File(context.cacheDir, "hdr-path-consistency").apply { deleteRecursively() }
    }

    @After
    fun tearDown() {
        camera.close()
        surface.release()
        texture.release()
        root.deleteRecursively()
    }

    @Test
    fun memoryAndFolderInputsMatch() = runBlocking {
        camera.open(main, surface, settings)
        withTimeout(3_000) { camera.state.first { it is HdrCameraState.Previewing } }
        withTimeout(5_000) { camera.shutterReady.first { it } }
        delay(500)
        val shot = camera.shoot(0)
        val memorySummary: String
        val folderSummary: String
        try {
            val folder = HdrBurstWriter.write(shot, BurstStore(root), LocalDateTime.now())
            memorySummary = PipelineJobs.prepareMemory(
                BurstManifestJson.encode(shot.manifest),
                DngColor.toJson(shot.color),
                shot.frames.map { it.buffer },
                shot.shutterNs,
            ).use { it.inputSummaryJson() }
            shot.release()
            folderSummary = PipelineJobs.prepareFolder(folder.path, shot.shutterNs).use { it.inputSummaryJson() }
        } finally {
            shot.release()
        }
        Log.i("EdgeCamM3", "memory input $memorySummary")
        Log.i("EdgeCamM3", "folder input $folderSummary")

        val m = Json.parseToJsonElement(memorySummary).jsonObject
        val f = Json.parseToJsonElement(folderSummary).jsonObject
        assertTrue("memory prepare found no frames: $memorySummary", (m["frames"] as JsonPrimitive).content.toInt() > 0)
        for (key in listOf("frames", "longFrames", "width", "height", "cfa")) {
            assertEquals("input $key", m[key], f[key])
        }
        val mc = m["color"] as? JsonObject ?: error("memory input has no colour: $memorySummary")
        val fc = f["color"] as? JsonObject ?: error("folder input has no colour: $folderSummary")
        assertEquals("colour keys", mc.keys, fc.keys)
        for (key in mc.keys) assertClose("color.$key", mc.getValue(key), fc.getValue(key))
    }

    private fun assertClose(path: String, a: JsonElement, b: JsonElement) {
        when {
            a is JsonArray && b is JsonArray -> {
                assertEquals("$path size", a.size, b.size)
                a.indices.forEach { assertClose("$path[$it]", a[it], b[it]) }
            }
            a is JsonPrimitive && b is JsonPrimitive && !a.isString && !b.isString &&
                a.doubleOrNull != null && b.doubleOrNull != null ->
                assertTrue("$path: ${a.content} vs ${b.content}", abs(a.doubleOrNull!! - b.doubleOrNull!!) <= 1e-6)
            a is JsonNull || b is JsonNull -> assertEquals(path, a, b)
            else -> assertEquals(path, a, b)
        }
    }
}

package com.edgecam.app

import android.Manifest
import android.content.Context
import android.graphics.ImageFormat
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.hardware.camera2.CameraManager
import android.util.Log
import android.view.Surface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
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
import com.edgecam.core.night.NightSettings
import com.edgecam.core.night.BurstStyle
import com.edgecam.core.night.NightPlan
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
    // The runner can retain earlier test instances. Reuse the same RAW pool as the activity does.
    companion object {
        private var sharedPool: FramePool? = null

        @JvmStatic @org.junit.AfterClass
        fun releasePool() { sharedPool = null }
    }

    private val pool get() = requireNotNull(sharedPool)
    private lateinit var previewReader: ImageReader
    private lateinit var surface: Surface
    private lateinit var camera: ZslHdrCamera
    private lateinit var root: File

    @Before
    fun setUp() {
        val raw = checkNotNull(ZslHdrCamera.rawSize(characteristics)) { "main camera has no RAW stream" }
        if (sharedPool == null) sharedPool = FramePool(2 * settings.baseFrames + 1, raw.width * raw.height * 2)
        val preview = ZslHdrCamera.previewSize(characteristics)
        // Drain the preview during finite bursts just as a visible viewfinder would.
        previewReader = ImageReader.newInstance(preview.width, preview.height, ImageFormat.PRIVATE, 2)
        previewReader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(Looper.getMainLooper()))
        surface = previewReader.surface
        camera = ZslHdrCamera(context, pool)
        root = File(context.cacheDir, "hdr-path-consistency").apply { deleteRecursively() }
    }

    @After
    fun tearDown() {
        if (::camera.isInitialized) camera.close()
        if (::previewReader.isInitialized) previewReader.close()
        if (::root.isInitialized) root.deleteRecursively()
    }

    @Test
    fun meteredNightBurstThroughNativePipeline() = checkMode(BurstStyle.NIGHT)

    @Test
    fun superResolutionBurst() = checkMode(BurstStyle.SUPER_RES)

    @Test
    fun astroBurst() = checkMode(BurstStyle.ASTRO)

    private fun checkMode(style: BurstStyle) = runBlocking<Unit> {
        val ns = NightSettings()
        camera = ZslHdrCamera(context, pool, nightSettings = ns, style = style)
        camera.open(main, surface, settings)
        withTimeout(5000) { camera.shutterReady.first { it } }
        delay(1200)
        val shot = camera.shoot(0)
        try {
            val plan = shot.plan as NightPlan
            assertEquals(style, plan.style)
            Log.i("EdgeCamBurst", "$style requested=${plan.frames} periodNs=${plan.frameDurationNs} received=${shot.frames.size} elapsedMs=${(shot.framesReadyNs - shot.shutterNs)/1_000_000}")
            assertEquals(plan.frames, shot.frames.size)
            val manifest = BurstManifestJson.encode(shot.manifest)
            PipelineJobs.prepareMemory(manifest, DngColor.toJson(shot.color), shot.frames.map { it.buffer }, shot.shutterNs).use { job ->
                shot.release()
                job.run(null, style.params(ns, true), shot.rotationDegrees)
                val result = job.result()
                assertTrue(result.status.toString(), result.ok)
                val size = requireNotNull(result.finished)
                assertEquals(4080, maxOf(size.width, size.height))
                assertEquals(3056, minOf(size.width, size.height))
                assertTrue(result.gainMap != null)
                val report = requireNotNull(result.report).jsonObject
                when (style) {
                    BurstStyle.NIGHT -> assertEquals(JsonPrimitive("ev"), report.getValue("night").jsonObject["keySource"])
                    BurstStyle.SUPER_RES -> assertEquals(JsonPrimitive(2), report.getValue("superRes").jsonObject["zoom"])
                    BurstStyle.ASTRO -> assertTrue(report.containsKey("astro"))
                }
                Log.i("EdgeCamBurst", "mode=$style size=$size frames=${plan.frames} captureMs=${(shot.framesReadyNs - shot.shutterNs)/1_000_000} " +
                    "timings=${result.timingsMs} sr=${report["superRes"]} astro=${report["astro"]} trackedPeak=${report["trackedPeakBytes"]}")
            }
        } finally {
            shot.release()
        }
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

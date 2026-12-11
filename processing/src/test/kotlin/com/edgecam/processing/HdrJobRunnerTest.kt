package com.edgecam.processing

import com.edgecam.core.jobs.JobInput
import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.jobs.JobState
import com.edgecam.core.jobs.MemoryInputRegistry
import com.edgecam.core.jpeg.ExifFields
import com.edgecam.pipelinejni.GainMapInfo
import com.edgecam.pipelinejni.ImageSize
import com.edgecam.pipelinejni.PipelineResult
import com.edgecam.pipelinejni.PipelineStatus
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HdrJobRunnerTest {
    private val log = mutableListOf<String>()
    private val tmp: File = Files.createTempDirectory("runner").toFile().also { it.deleteOnExit() }
    private val cacheDir = File(tmp, "cache").also { it.mkdirs() }
    private val keptDir = File(tmp, "bursts")
    private val inputs = MemoryInputRegistry<ShotInput>()

    // ---- fakes ----

    private inner class FakePrepared(private val results: ArrayDeque<PipelineResult>) : PreparedJob {
        val runs = mutableListOf<Triple<String?, String, Int>>()
        var closes = 0
        private var last: PipelineResult? = null

        override fun run(calibrationDir: String?, paramsJson: String, rotationDegrees: Int): PipelineResult {
            log += "run"
            runs += Triple(calibrationDir, paramsJson, rotationDegrees)
            last = results.removeFirstOrNull() ?: last
            return last!!
        }

        override fun copyRgba(dst: ByteBuffer, rowBytes: Int): Boolean {
            log += "copyRgba"
            val size = last!!.finished!!
            assertTrue(dst.isDirect, "rgba buffer is direct")
            assertEquals(size.width * size.height * 4, dst.capacity())
            assertEquals(size.width * 4, rowBytes)
            return true
        }

        override fun copyGainMap(dst: ByteBuffer, rowBytes: Int): Boolean {
            log += "copyGainMap"
            val g = last!!.gainMap!!
            assertTrue(dst.isDirect, "gain buffer is direct")
            assertEquals(g.width * g.height, dst.capacity())
            assertEquals(g.width, rowBytes)
            return true
        }

        override fun writeLinearDng(path: String): String? {
            log += "writeLinearDng"
            File(path).writeBytes(byteArrayOf(1, 2, 3))
            return null
        }

        override fun close() { closes++; log += "close" }
    }

    private inner class FakeGateway(vararg results: PipelineResult) : PipelineGateway {
        val prepared = FakePrepared(ArrayDeque(results.toList()))
        var folderPrepared: String? = null
        var memoryPrepared: ShotInput? = null

        override fun prepareMemory(input: ShotInput): PreparedJob { log += "prepare"; memoryPrepared = input; return prepared }

        override fun prepareFolder(folder: String, shutterNs: Long): PreparedJob {
            log += "prepareFolder"; folderPrepared = folder; return prepared
        }
    }

    private inner class FakeWriter(private val bytes: ByteArray) : UltraHdrWriter {
        var gainSeen: GainMapInfo? = null
        override fun encode(rgba: ByteBuffer, width: Int, height: Int, gain: ByteBuffer?, gainInfo: GainMapInfo?): EncodedImage {
            log += "encode"
            gainSeen = gainInfo
            return EncodedImage(bytes)
        }
    }

    private inner class FakeSaver : MediaSaver {
        val jpegNames = mutableListOf<String>()
        val dngNames = mutableListOf<String>()
        var savedJpeg: ByteArray? = null
        override fun saveJpeg(displayName: String, bytes: ByteArray): String {
            log += "saveJpeg"; jpegNames += displayName; savedJpeg = bytes; return "content://media/jpeg/1"
        }
        override fun saveDng(displayName: String, file: File): String {
            log += "saveDng"; dngNames += displayName; assertTrue(file.isFile); return "content://media/dng/1"
        }
    }

    // ---- fixtures ----

    private var clock = 1_000L
    private val checkpoints = mutableListOf<JobRecord>()

    private fun runner(gateway: PipelineGateway, writer: UltraHdrWriter, saver: MediaSaver) = HdrJobRunner(
        pipeline = gateway, writer = writer, saver = saver, inputs = inputs,
        exifFor = { _, _ -> ExifFields("EdgeCam", "Test", "EdgeCam 0.1", LocalDateTime.of(2026, 12, 12, 10, 0), 10_000_000, 400, 1.8, 5.0) },
        now = { clock += 10; clock }, peakRss = { 123_456L }, cacheDir = cacheDir,
        thermalStatus = { 1 }, checkpoint = { checkpoints += it },
    )

    private fun input(): ShotInput = ShotInput("{}", "{}", listOf(ByteBuffer.allocateDirect(8).order(ByteOrder.LITTLE_ENDIAN)), 5L) {
        log += "release"
    }

    private fun record(
        kind: String = "memory", folder: String? = null, calibrationDir: String? = null,
        keepRaw: Boolean = false, keepInputBurst: Boolean = false,
    ) = JobRecord(
        jobId = "20261212-101010-123", createdAtMs = 1_765_534_210_123L, state = JobState.RUNNING, attempts = 1,
        cameraId = "0", input = JobInput(kind, folder), hotPath = kind, paramsJson = """{"maxFrames":8}""",
        rotationDegrees = 90, keepRaw = keepRaw, keepInputBurst = keepInputBurst, calibrationDir = calibrationDir,
    )

    private val report = Json.parseToJsonElement(
        """{"framesUsed": [0, 1, 2, 3], "burst": {"framesUsed": 9, "exposureNs": 10000000, "iso": 400},
           |"bracket": {"present": true, "used": true}, "calibration": "none"}""".trimMargin(),
    )

    private fun ok(linear: Boolean = false) = PipelineResult(
        PipelineStatus("ok", ""), finished = ImageSize(8, 6),
        gainMap = GainMapInfo(2, 2, 1.0, 4.0, 1.0, 1.0 / 64, 1.0 / 64), linearAvailable = linear, rotationDegrees = 90,
        report = report,
    )

    private fun refused(code: String, message: String) = PipelineResult(PipelineStatus(code, message))

    private fun submit(job: JobRecord = record()): JobRecord { inputs.put(job.jobId, input()); return job }

    // ---- tests ----

    @Test fun memoryJobHappyPath() = runBlocking {
        val gateway = FakeGateway(ok())
        val writer = FakeWriter(UltraHdrBytes.build())
        val saver = FakeSaver()
        val done = runner(gateway, writer, saver).run(submit())

        assertEquals(listOf("prepare", "release", "run", "copyRgba", "copyGainMap", "encode", "saveJpeg", "close"), log)
        assertEquals(JobState.DONE, done.state, done.error)
        assertEquals("content://media/jpeg/1", done.outputUri)
        assertEquals(true, done.ultraHdr)
        assertEquals("none", done.calibration)
        assertEquals(4, done.framesUsed)
        assertEquals(true, done.longFrame)
        assertEquals(123_456L, done.peakRssBytes)
        assertEquals(1, done.thermalStatus)
        assertEquals(report, done.pipelineReport)
        assertEquals(Triple(null, """{"maxFrames":8}""", 90), gateway.prepared.runs.single())
        assertEquals(1, gateway.prepared.closes)
        assertEquals(4.0, writer.gainSeen!!.ratioMax)
        assertNull(done.rawUri)
        assertTrue(done.warnings.isEmpty(), done.warnings.toString())
        assertTrue(Regex("""EdgeCam_\d{8}_\d{6}_\d{3}\.jpg""").matches(saver.jpegNames.single()), saver.jpegNames.single())
        // EXIF went in after SOI and the file is still Ultra HDR.
        val saved = saver.savedJpeg!!
        assertEquals(0xE1, saved[3].toInt() and 0xFF)
        val t = done.timings
        val chain = listOf(t.startedNs, t.preparedNs, t.pipelineDoneNs, t.encodedNs, t.savedNs)
        assertTrue(chain.all { it != null }, chain.toString())
        assertEquals(chain.map { it!! }.sorted(), chain.map { it!! })
    }

    @Test fun releaseEvenOnFailure() = runBlocking {
        val gateway = FakeGateway(refused("invalidInput", "bad"))
        val done = runner(gateway, FakeWriter(UltraHdrBytes.plain()), FakeSaver()).run(submit())
        assertEquals(JobState.FAILED, done.state)
        assertEquals("bad", done.error)
        assertEquals(1, log.count { it == "release" })
        assertEquals(1, gateway.prepared.closes)
        assertEquals(listOf("prepare", "release", "run", "close"), log)
    }

    @Test fun releaseWhenPrepareThrows() = runBlocking {
        val gateway = object : PipelineGateway {
            override fun prepareMemory(input: ShotInput): PreparedJob { log += "prepare"; throw IllegalArgumentException("frame 0 is not little-endian") }
            override fun prepareFolder(folder: String, shutterNs: Long): PreparedJob = error("unused")
        }
        val done = runner(gateway, FakeWriter(UltraHdrBytes.plain()), FakeSaver()).run(submit())
        assertEquals(JobState.FAILED, done.state)
        assertEquals("IllegalArgumentException: frame 0 is not little-endian", done.error)
        assertEquals(listOf("prepare", "release"), log)
    }

    @Test fun budgetRetry() = runBlocking {
        val gateway = FakeGateway(
            refused("budgetExceeded", "estimated peak 900 bytes for 8 frames of 4096x3072 exceeds the memory budget of 800 bytes; the budget fits at most 5 frames"),
            ok(),
        )
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), FakeSaver()).run(submit())
        assertEquals(JobState.DONE, done.state, done.error)
        val runs = gateway.prepared.runs
        assertEquals(2, runs.size)
        assertEquals(5, Json.parseToJsonElement(runs[1].second).jsonObject["maxFrames"]!!.jsonPrimitive.int)
        assertEquals(listOf("reduced to 5 frames"), done.warnings)
        assertEquals(1, log.count { it == "prepare" }, "a retry reruns the same job (D20)")
    }

    // ---- final review I1: a long frame whose ratio is below minRatio never loses the photo ----

    private fun frameJson(ts: Long, exposureNs: Long, iso: Int, role: String, file: String? = null) =
        """{"sensorTimestampNs":$ts,"exposureTimeNs":$exposureNs,"iso":$iso,"bracketRole":"$role"""" +
            (if (file != null) ""","file":"$file"""" else "") + "}"

    /** Base frames at 10 ms ISO 100 and a long frame at [longNs] ISO 100 interleaved (ratio longNs / 10 ms). */
    private fun manifest(longNs: Long, files: Boolean = false) = """{"cameraId":"0","frames":[""" + listOf(
        frameJson(100, 10_000_000, 100, "base", "frame_00.dng".takeIf { files }),
        frameJson(200, longNs, 100, "long", "frame_01.dng".takeIf { files }),
        frameJson(300, 10_000_000, 100, "base", "frame_02.dng".takeIf { files }),
    ).joinToString(",") + "]}"

    private fun buffers(n: Int) = List(n) { ByteBuffer.allocateDirect(8).order(ByteOrder.LITTLE_ENDIAN) }

    @Test fun ratioRefusalRerunsWithBracketingOff() = runBlocking {
        val gateway = FakeGateway(refused("invalidInput", "long frame ratio below 1.5 (nominal 1.2, frame 8)"), ok())
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), FakeSaver()).run(submit())
        assertEquals(JobState.DONE, done.state, done.error)
        val runs = gateway.prepared.runs
        assertEquals(2, runs.size)
        val bracket = Json.parseToJsonElement(runs[1].second).jsonObject["bracket"]!!.jsonObject
        assertEquals("false", bracket["enabled"]!!.jsonPrimitive.content)
        assertEquals(1.000001, bracket["minRatio"]!!.jsonPrimitive.content.toDouble())
        assertEquals(8, Json.parseToJsonElement(runs[1].second).jsonObject["maxFrames"]!!.jsonPrimitive.int)
        assertEquals(false, done.longFrame, "the report says used, but the long frame was ignored")
        assertEquals(
            listOf("long frame dropped: long frame ratio below 1.5 (nominal 1.2, frame 8); processed with bracketing off"),
            done.warnings,
        )
        assertEquals(1, log.count { it == "prepare" }, "the same prepared job (P1)")
        assertEquals(1, log.count { it == "release" })
    }

    @Test fun ratioRefusalIsRetriedOnlyOnce() = runBlocking {
        val gateway = FakeGateway(refused("invalidInput", "long frame ratio below 1.5 (nominal 0.6, frame 8)"))
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), FakeSaver()).run(submit())
        assertEquals(JobState.FAILED, done.state)
        assertEquals(2, gateway.prepared.runs.size)
    }

    @Test fun memoryLongBelowMinRatioIsLeftOutBeforePrepare() = runBlocking {
        val frames = buffers(3)
        var releases = 0
        val job = record()
        inputs.put(job.jobId, ShotInput(manifest(longNs = 12_000_000), "{}", frames, 5L) { releases++ })
        val gateway = FakeGateway(ok())
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), FakeSaver()).run(job)
        assertEquals(JobState.DONE, done.state, done.error)
        val prepared = gateway.memoryPrepared!!
        assertEquals(listOf(frames[0], frames[2]), prepared.frames, "the long frame's buffer is left out")
        val kept = Json.parseToJsonElement(prepared.manifestJson).jsonObject["frames"]!!.jsonArray
        assertEquals(listOf(100L, 300L), kept.map { it.jsonObject["sensorTimestampNs"]!!.jsonPrimitive.long })
        assertEquals(false, done.longFrame)
        assertEquals(listOf("long frame dropped: exposure ratio 1.20 below 1.50"), done.warnings)
        assertEquals(1, gateway.prepared.runs.size, "no refusal, no rerun")
        assertEquals(1, releases, "the original input releases every buffer once")
    }

    @Test fun memoryLongAtOrAboveMinRatioIsKept() = runBlocking {
        val job = record()
        val original = ShotInput(manifest(longNs = 20_000_000), "{}", buffers(3), 5L) {}
        inputs.put(job.jobId, original)
        val gateway = FakeGateway(ok())
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), FakeSaver()).run(job)
        assertTrue(gateway.memoryPrepared === original)
        assertEquals(true, done.longFrame)
        assertTrue(done.warnings.isEmpty(), done.warnings.toString())
    }

    @Test fun folderLongBelowMinRatioIsMarkedDropped() = runBlocking {
        val folder = File(tmp, "hdr-inputs/b2").also { it.mkdirs() }
        File(folder, "burst.json").writeText(manifest(longNs = 12_000_000, files = true))
        val gateway = FakeGateway(ok())
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), FakeSaver()).run(record(kind = "folder", folder = folder.path))
        assertEquals(JobState.DONE, done.state, done.error)
        val frames = Json.parseToJsonElement(File(folder, "burst.json").readText()).jsonObject["frames"]!!.jsonArray
        assertEquals(listOf(null, "true", null), frames.map { it.jsonObject["dropped"]?.jsonPrimitive?.content })
        assertEquals(false, done.longFrame)
        assertEquals(listOf("long frame dropped: exposure ratio 1.20 below 1.50"), done.warnings)
        assertFalse(File(folder, "burst.json.tmp").exists())
    }

    @Test fun calibrationRefused() = runBlocking {
        val gateway = FakeGateway(refused("calibrationMismatch", "cameraId differs"), ok())
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), FakeSaver()).run(submit(record(calibrationDir = "/cal/0")))
        assertEquals(JobState.DONE, done.state, done.error)
        val runs = gateway.prepared.runs
        assertEquals("/cal/0", runs[0].first)
        assertNull(runs[1].first)
        assertEquals("refused: cameraId differs; processed uncalibrated", done.calibration)
        assertEquals(1, log.count { it == "prepare" })
    }

    @Test fun calibrationLoadErrorFallsBack() = runBlocking {
        val gateway = FakeGateway(refused("invalidInput", "calibration: calibration.json missing"), ok())
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), FakeSaver()).run(submit(record(calibrationDir = "/cal/0")))
        assertEquals(JobState.DONE, done.state, done.error)
        assertNull(gateway.prepared.runs[1].first)
        assertEquals("refused: calibration: calibration.json missing; processed uncalibrated", done.calibration)
    }

    @Test fun calibratedRunSaysStore() = runBlocking {
        val gateway = FakeGateway(ok())
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), FakeSaver()).run(submit(record(calibrationDir = "/cal/0")))
        assertEquals("store", done.calibration)
    }

    @Test fun missingMemoryInput() = runBlocking {
        val gateway = FakeGateway(ok())
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), FakeSaver()).run(record())
        assertEquals(JobState.FAILED, done.state)
        assertEquals("input was in memory when the app stopped", done.error)
        assertTrue(log.isEmpty(), log.toString())
    }

    @Test fun sdrFallback() = runBlocking {
        val done = runner(FakeGateway(ok()), FakeWriter(UltraHdrBytes.plain()), FakeSaver()).run(submit())
        assertEquals(JobState.DONE, done.state, done.error)
        assertEquals(false, done.ultraHdr)
    }

    @Test fun keepRaw() = runBlocking {
        val saver = FakeSaver()
        val done = runner(FakeGateway(ok(linear = true)), FakeWriter(UltraHdrBytes.build()), saver).run(submit(record(keepRaw = true)))
        assertEquals(JobState.DONE, done.state, done.error)
        val stamp = saver.jpegNames.single().removeSuffix(".jpg")
        assertEquals(listOf("$stamp.dng"), saver.dngNames)
        assertEquals("content://media/dng/1", done.rawUri)
        assertTrue(cacheDir.listFiles()!!.isEmpty(), "cache DNG removed")
    }

    @Test fun keepRawWithoutLinearSaysSo() = runBlocking {
        val saver = FakeSaver()
        val done = runner(FakeGateway(ok(linear = false)), FakeWriter(UltraHdrBytes.build()), saver).run(submit(record(keepRaw = true)))
        assertEquals(JobState.DONE, done.state)
        assertTrue(saver.dngNames.isEmpty())
        assertNull(done.rawUri)
        assertEquals(listOf("RAW requested but the pipeline produced no linear image"), done.warnings)
    }

    @Test fun folderJobLeavesInputToTheQueue() = runBlocking {
        val folder = File(tmp, "hdr-inputs/b1").also { it.mkdirs(); File(it, "burst.json").writeText("{}") }
        val gateway = FakeGateway(ok())
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), FakeSaver())
            .run(record(kind = "folder", folder = folder.path))
        assertEquals(JobState.DONE, done.state, done.error)
        assertEquals(folder.path, gateway.folderPrepared)
        assertEquals("prepareFolder", log.first())
        assertFalse("release" in log)
        assertTrue(folder.isDirectory, "deleted by the queue's onFinished after DONE is written, not here")
    }

    @Test fun outOfMemoryFails() = runBlocking {
        val gateway = FakeGateway(ok())
        val writer = object : UltraHdrWriter {
            override fun encode(rgba: ByteBuffer, width: Int, height: Int, gain: ByteBuffer?, gainInfo: GainMapInfo?): EncodedImage =
                throw OutOfMemoryError("Failed to allocate")
        }
        val done = runner(gateway, writer, FakeSaver()).run(submit())
        assertEquals(JobState.FAILED, done.state)
        assertEquals("out of memory", done.error)
        assertEquals(1, gateway.prepared.closes)
        assertEquals(1, log.count { it == "release" })
    }

    @Test fun notUltraHdrWarns() = runBlocking {
        val done = runner(FakeGateway(ok()), FakeWriter(UltraHdrBytes.plain()), FakeSaver()).run(submit())
        assertEquals(false, done.ultraHdr)
        assertEquals(listOf("the encoder did not write an Ultra HDR file; saved as SDR JPEG"), done.warnings)
    }

    @Test fun exifFailureKeepsUnsplicedBytes() = runBlocking {
        val withExif = UltraHdrBytes.withExif()
        val saver = FakeSaver()
        val done = runner(FakeGateway(ok()), FakeWriter(withExif), saver).run(submit())
        assertEquals(JobState.DONE, done.state, done.error)
        assertTrue(saver.savedJpeg!!.contentEquals(withExif), "saved without a second Exif segment")
        assertEquals(1, done.warnings.size, done.warnings.toString())
        assertTrue(done.warnings[0].startsWith("EXIF not written: "), done.warnings[0])
    }

    @Test fun calibrationAndBudgetRetriesInOneJob() = runBlocking {
        val gateway = FakeGateway(
            refused("calibrationMismatch", "cameraId differs"),
            refused("budgetExceeded", "the budget fits at most 4 frames"),
            ok(),
        )
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), FakeSaver()).run(submit(record(calibrationDir = "/cal/0")))
        assertEquals(JobState.DONE, done.state, done.error)
        val runs = gateway.prepared.runs
        assertEquals(listOf("/cal/0", null, null), runs.map { it.first })
        assertEquals(4, Json.parseToJsonElement(runs[2].second).jsonObject["maxFrames"]!!.jsonPrimitive.int)
        assertEquals("refused: cameraId differs; processed uncalibrated", done.calibration)
        assertEquals(listOf("reduced to 4 frames"), done.warnings)
        assertEquals(1, log.count { it == "prepare" })
    }

    @Test fun longFrameFalseWithoutBracket() {
        assertEquals(false, HdrJobRunner.longFrame(Json.parseToJsonElement("""{"bracket": {"present": false}}""")))
        assertEquals(true, HdrJobRunner.longFrame(Json.parseToJsonElement("""{"bracket": {"present": true, "used": true}}""")))
        assertNull(HdrJobRunner.longFrame(Json.parseToJsonElement("""{}""")))
    }

    @Test fun checkpointAfterSave() = runBlocking {
        val done = runner(FakeGateway(ok(linear = true)), FakeWriter(UltraHdrBytes.build()), FakeSaver())
            .run(submit(record(keepRaw = true)))
        assertEquals(JobState.DONE, done.state, done.error)
        assertEquals(2, checkpoints.size, "after the JPEG and after the DNG")
        assertEquals(JobState.RUNNING, checkpoints[0].state)
        assertEquals("content://media/jpeg/1", checkpoints[0].outputUri)
        assertNull(checkpoints[0].rawUri)
        assertEquals("content://media/dng/1", checkpoints[1].rawUri)
    }

    @Test fun recoveredAfterSaveDoesNotSaveAgain() = runBlocking {
        val gateway = FakeGateway(ok())
        val saver = FakeSaver()
        val job = record(kind = "folder", folder = "/gone", keepRaw = true).copy(outputUri = "content://media/jpeg/9", ultraHdr = true)
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), saver).run(job)
        assertEquals(JobState.DONE, done.state, done.error)
        assertEquals("content://media/jpeg/9", done.outputUri)
        assertTrue(log.isEmpty(), "no prepare, no encode, no save: $log")
        assertEquals(
            listOf("the app stopped after the photo was saved; the record was finished on restart",
                "RAW requested but not saved before the app stopped"),
            done.warnings,
        )
    }

    @Test fun saverFailureFails() = runBlocking {
        val gateway = FakeGateway(ok())
        val saver = object : MediaSaver {
            override fun saveJpeg(displayName: String, bytes: ByteArray): String = throw java.io.IOException("insert failed")
            override fun saveDng(displayName: String, file: File): String = error("unused")
        }
        val done = runner(gateway, FakeWriter(UltraHdrBytes.build()), saver).run(submit())
        assertEquals(JobState.FAILED, done.state)
        assertEquals("IOException: insert failed", done.error)
        assertEquals(1, gateway.prepared.closes)
    }

    @Test fun framesUsedUnderBurst() {
        val r = Json.parseToJsonElement("""{"burst": {"framesUsed": 7}}""")
        assertEquals(7, HdrJobRunner.framesUsed(r))
        assertNull(HdrJobRunner.framesUsed(null))
        assertEquals(3, HdrJobRunner.framesUsed(Json.parseToJsonElement("""{"framesUsed": 3}""")))
    }

    @Test fun vmHwmParsed() {
        val status = "Name:\tedgecam\nVmPeak:\t  999 kB\nVmHWM:\t  2048 kB\nVmRSS:\t 1000 kB\n"
        assertEquals(2048L * 1024, PeakRss.parse(status))
        assertNull(PeakRss.parse("Name:\tx\n"))
    }
}

/** A minimal multi-picture JPEG with an hdrgm XMP packet (copied from core's JpegFixtures, big-endian MPF). */
internal object UltraHdrBytes {
    private const val HDRGM_XMP = "http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta><rdf:Description hdrgm:Version=\"1.0\"/></x:xmpmeta>"
    private val SOI = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
    private val EOI = byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    private val SOS_STUB = byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 4, 0, 0, 0x12, 0x34, 0x56)

    private fun segment(marker: Int, payload: ByteArray): ByteArray {
        val len = payload.size + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + payload
    }
    private fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun be16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())

    fun plain(): ByteArray =
        SOI + segment(0xE0, "JFIF\u0000".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(1, 1, 0, 0, 1, 0, 1, 0, 0)) + SOS_STUB + EOI

    private fun mpf(secondaryOffset: Int, secondarySize: Int, primarySize: Int): ByteArray {
        val o = ByteArrayOutputStream()
        o.write("MPF\u0000".toByteArray(Charsets.ISO_8859_1))
        o.write(byteArrayOf(0x4D, 0x4D, 0, 0x2A)); o.write(be32(8))
        o.write(be16(3))
        o.write(be16(0xB000)); o.write(be16(7)); o.write(be32(4)); o.write("0100".toByteArray())
        o.write(be16(0xB001)); o.write(be16(4)); o.write(be32(1)); o.write(be32(2))
        o.write(be16(0xB002)); o.write(be16(7)); o.write(be32(32)); o.write(be32(8 + 2 + 36 + 4))
        o.write(be32(0))
        o.write(be32(0x20030000)); o.write(be32(primarySize)); o.write(be32(0)); o.write(be16(0)); o.write(be16(0))
        o.write(be32(0)); o.write(be32(secondarySize)); o.write(be32(secondaryOffset)); o.write(be16(0)); o.write(be16(0))
        return segment(0xE2, o.toByteArray())
    }

    /** An Ultra HDR JPEG that already carries an Exif APP1, which ExifSplicer refuses. */
    fun withExif(): ByteArray {
        val p = build()
        return p.copyOfRange(0, 2) + segment(0xE1, "Exif\u0000\u0000II*\u0000".toByteArray(Charsets.ISO_8859_1)) + p.copyOfRange(2, p.size)
    }

    fun build(): ByteArray {
        val secondary = SOI + SOS_STUB + EOI
        val head = SOI + segment(0xE1, HDRGM_XMP.toByteArray(Charsets.ISO_8859_1))
        val mpfLen = mpf(0, 0, 0).size
        val primarySize = head.size + mpfLen + SOS_STUB.size + EOI.size
        val mpfHeaderPos = head.size + 4 + 4
        return head + mpf(primarySize - mpfHeaderPos, secondary.size, primarySize) + SOS_STUB + EOI + secondary
    }
}

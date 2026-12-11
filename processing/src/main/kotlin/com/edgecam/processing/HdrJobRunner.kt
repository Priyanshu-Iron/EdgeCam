package com.edgecam.processing

import com.edgecam.core.hdr.HdrParams
import com.edgecam.core.hdr.LongFrameRatio
import com.edgecam.core.jobs.JobRecord
import com.edgecam.core.jobs.JobRunner
import com.edgecam.core.jobs.JobState
import com.edgecam.core.jobs.JobTimings
import com.edgecam.core.jobs.MemoryInputRegistry
import com.edgecam.core.jpeg.ExifFields
import com.edgecam.core.jpeg.ExifSplicer
import com.edgecam.core.jpeg.UltraHdrInspector
import com.edgecam.pipelinejni.GainMapInfo
import com.edgecam.pipelinejni.PipelineResult
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.nio.ByteBuffer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Runs one HDR job (spec 6.7 and 7): prepare (memory or folder) -> release the frames -> run, with at most one retry
 * for the budget (fewer frames, D20) and one for a refused calibration (uncalibrated, D19), both on the same prepared
 * job -> copy RGBA and gain map -> Ultra HDR encode -> EXIF -> inspect -> MediaStore (+ linear DNG).
 * Final review I1: a long frame whose exposure ratio to the base frames is below bracket.minRatio is left out before
 * prepare (memory: dropped from the input; folder: marked dropped in burst.json), and a "long frame ratio below"
 * refusal still reruns once with bracketing off; either way the record says longFrame=false with a warning.
 * Every outcome is a DONE or FAILED record; the prepared job is always closed and a memory input released exactly once.
 * An OutOfMemoryError (large RGBA, bitmap and JPEG buffers) fails the job with "out of memory" instead of the process.
 * The input folder is not touched here: the queue's onFinished ([InputCleanup]) disposes of it once the final record
 * is on disk. [checkpoint] receives the record (still RUNNING) right after each MediaStore save, so a restart finds the
 * URI and finishes the record without saving the photo twice. Blocking: call it on a background dispatcher.
 */
class HdrJobRunner(
    private val pipeline: PipelineGateway,
    private val writer: UltraHdrWriter,
    private val saver: MediaSaver,
    private val inputs: MemoryInputRegistry<ShotInput>,
    private val exifFor: (JobRecord, PipelineResult) -> ExifFields,
    private val now: () -> Long,
    private val peakRss: () -> Long?,
    private val cacheDir: File,
    private val thermalStatus: () -> Int?,
    private val checkpoint: (JobRecord) -> Unit = {},
) : JobRunner {

    override suspend fun run(job: JobRecord): JobRecord {
        val run = Run(job.copy(timings = job.timings.copy(startedNs = now()), error = null))
        return run.execute()
    }

    /** The mutable state of one job while it runs. */
    private inner class Run(private var rec: JobRecord) {
        private val warnings = rec.warnings.toMutableList()
        private var calibration: String? = null
        private var report: JsonElement? = null
        private var errorMessage = ""
        /** The long frame was left out for its exposure ratio (final review I1); the record says longFrame=false. */
        private var longDropped = false

        private val minRatio: Double = runCatching {
            LongFrameRatio.minRatioOf(Json.parseToJsonElement(rec.paramsJson).jsonObject)
        }.getOrDefault(LongFrameRatio.DEFAULT_MIN_RATIO)

        /** The manifest's long frame (index, ratio) when its ratio is below minRatio, else null (also when unreadable). */
        private fun lowRatioLong(manifest: JsonObject): Pair<Int, Double>? {
            val (index, ratio) = LongFrameRatio.manifestRatio(manifest) ?: return null
            return if (LongFrameRatio.tooLow(ratio, minRatio)) index to ratio else null
        }

        /** Memory input: a long frame the pipeline would refuse for its ratio is left out of the prepared burst. */
        private fun withoutLowRatioLong(input: ShotInput): ShotInput {
            val manifest = runCatching { Json.parseToJsonElement(input.manifestJson).jsonObject }.getOrNull() ?: return input
            val frameCount = (manifest["frames"] as? JsonArray)?.size ?: return input
            if (frameCount != input.frames.size) return input
            val (index, ratio) = lowRatioLong(manifest) ?: return input
            dropLong(LongFrameRatio.droppedWarning(ratio, minRatio))
            // The original input still owns every buffer and is released by the caller; this view releases nothing.
            return ShotInput(
                manifestJson = LongFrameRatio.withoutFrame(manifest, index).toString(),
                colorJson = input.colorJson,
                frames = input.frames.filterIndexed { i, _ -> i != index },
                shutterNs = input.shutterNs,
                releaseFrames = {},
            )
        }

        /** Folder input: the same, by marking the long frame dropped in burst.json (the loader skips dropped frames). */
        private fun dropLowRatioLong(folder: File) {
            val file = File(folder, "burst.json")
            val manifest = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrNull() ?: return
            val (index, ratio) = lowRatioLong(manifest) ?: return
            val tmp = File(folder, "burst.json.tmp")
            tmp.writeText(LongFrameRatio.withFrameDropped(manifest, index).toString())
            if (!tmp.renameTo(file)) {
                tmp.delete()
                return // the pipeline still judges it; the refusal fallback below applies
            }
            dropLong(LongFrameRatio.droppedWarning(ratio, minRatio))
        }

        private fun dropLong(warning: String) {
            longDropped = true
            warnings += warning
        }

        fun execute(): JobRecord {
            if (rec.outputUri != null) return finishSaved()
            val memory = rec.input.kind == "memory"
            val input: ShotInput?
            val folder: File?
            if (memory) {
                input = inputs.take(rec.jobId) ?: return failed("input was in memory when the app stopped")
                folder = null
            } else {
                input = null
                folder = rec.input.folder?.let(::File)?.takeIf { it.isDirectory } ?: return failed("input folder missing")
            }

            var prepared: PreparedJob? = null
            try {
                prepared = if (input != null) {
                    // Review focus 1: the frames go back to the pool as soon as prepare has copied them, before run.
                    try { pipeline.prepareMemory(withoutLowRatioLong(input)) } finally { input.release() }
                } else {
                    dropLowRatioLong(folder!!)
                    pipeline.prepareFolder(folder.path, rec.timings.shutterNs ?: 0L)
                }
                timing { copy(preparedNs = now()) }

                val result = runWithRetries(prepared) ?: return failed(errorMessage)
                report = result.report
                timing { copy(pipelineDoneNs = now()) }

                val size = result.finished ?: return failed("the pipeline returned no image")
                val rgba = ByteBuffer.allocateDirect(size.width * size.height * 4)
                if (!prepared.copyRgba(rgba, size.width * 4)) return failed("could not copy the finished image")
                var gain: ByteBuffer? = null
                var gainInfo: GainMapInfo? = null
                result.gainMap?.let { info ->
                    val buffer = ByteBuffer.allocateDirect(info.width * info.height)
                    if (prepared.copyGainMap(buffer, info.width)) {
                        gain = buffer; gainInfo = info
                    } else {
                        warnings += "gain map could not be copied; saved as SDR"
                    }
                }

                val encoded = writer.encode(rgba, size.width, size.height, gain, gainInfo).bytes
                val jpeg = try {
                    ExifSplicer.insert(encoded, exifFor(rec, result))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    warnings += "EXIF not written: ${e.message}"
                    encoded
                }
                val ultraHdr = UltraHdrInspector.inspect(jpeg).isUltraHdr
                if (gainInfo != null && !ultraHdr) warnings += "the encoder did not write an Ultra HDR file; saved as SDR JPEG"
                timing { copy(encodedNs = now()) }

                val base = "EdgeCam_" + STAMP.format(Instant.ofEpochMilli(rec.createdAtMs))
                rec = rec.copy(
                    ultraHdr = ultraHdr, framesUsed = framesUsed(result.report),
                    longFrame = if (longDropped) false else longFrame(result.report),
                )
                rec = rec.copy(outputUri = saver.saveJpeg("$base.jpg", jpeg))
                checkpoint(snapshot())
                if (rec.keepRaw) {
                    saveRaw(prepared, result, base)?.let { uri ->
                        rec = rec.copy(rawUri = uri)
                        checkpoint(snapshot())
                    }
                }
                timing { copy(savedNs = now()) }

                rec = rec.copy(state = JobState.DONE)
                return finish()
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                return failed("out of memory")
            } catch (e: Exception) {
                return failed("${e::class.java.simpleName}: ${e.message}")
            } finally {
                prepared?.close()
            }
        }

        /** Null when the job failed (message in [errorMessage]). */
        private fun runWithRetries(prepared: PreparedJob): PipelineResult? {
            var params = rec.paramsJson
            var calibrationDir = rec.calibrationDir
            calibration = if (calibrationDir != null) "store" else "none"
            var budgetRetried = false
            var calibrationRetried = false
            var bracketRetried = false
            while (true) {
                val result = prepared.run(calibrationDir, params, rec.rotationDegrees)
                if (result.ok) return result
                val code = result.status.code
                val message = result.status.message
                if (code == "budgetExceeded" && !budgetRetried) {
                    val fit = AT_MOST.find(message)?.groupValues?.get(1)?.toIntOrNull()
                    if (fit != null && fit >= 1) {
                        budgetRetried = true
                        params = HdrParams.withMaxFrames(params, fit)
                        warnings += "reduced to $fit frames"
                        continue
                    }
                }
                // Final review I1: a long frame the checks above missed is ignored (bracketing off), not the photo lost.
                if (!bracketRetried && code == "invalidInput" && message.startsWith(RATIO_REFUSAL)) {
                    bracketRetried = true
                    params = HdrParams.withBracketOff(params)
                    dropLong(LongFrameRatio.DROPPED_PREFIX + message + "; processed with bracketing off")
                    continue
                }
                if (calibrationDir != null && !calibrationRetried && isCalibrationRefusal(code, message)) {
                    calibrationRetried = true
                    calibrationDir = null
                    calibration = "refused: $message; processed uncalibrated"
                    continue
                }
                report = result.report
                errorMessage = message.ifEmpty { code }
                return null
            }
        }

        private fun saveRaw(prepared: PreparedJob, result: PipelineResult, base: String): String? {
            if (!result.linearAvailable) {
                warnings += "RAW requested but the pipeline produced no linear image"
                return null
            }
            val file = File(cacheDir, "$base.dng")
            try {
                prepared.writeLinearDng(file.path)?.let { error ->
                    warnings += "linear DNG not written: $error"
                    return null
                }
                return saver.saveDng("$base.dng", file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warnings += "linear DNG not saved: ${e.message}"
                return null
            } finally {
                file.delete()
            }
        }

        private fun timing(change: JobTimings.() -> JobTimings) {
            rec = rec.copy(timings = rec.timings.change())
        }

        /** A restarted job whose photo was saved before the app stopped (recovery requeues it): finish the record. */
        private fun finishSaved(): JobRecord {
            inputs.take(rec.jobId)?.release()
            warnings += "the app stopped after the photo was saved; the record was finished on restart"
            if (rec.keepRaw && rec.rawUri == null) warnings += "RAW requested but not saved before the app stopped"
            rec = rec.copy(state = JobState.DONE)
            return finish()
        }

        private fun snapshot(): JobRecord = rec.copy(
            calibration = calibration ?: rec.calibration, warnings = warnings.toList(),
            pipelineReport = report ?: rec.pipelineReport,
        )

        private fun failed(error: String): JobRecord {
            rec = rec.copy(state = JobState.FAILED, error = error)
            return finish()
        }

        private fun finish(): JobRecord = rec.copy(
            calibration = calibration ?: rec.calibration, warnings = warnings.toList(),
            pipelineReport = report ?: rec.pipelineReport, peakRssBytes = peakRss(), thermalStatus = thermalStatus(),
        )
    }

    companion object {
        /** The pipeline's refusal of a long frame whose ratio is below bracket.minRatio. */
        const val RATIO_REFUSAL = "long frame ratio below"
        private val AT_MOST = Regex("""at most (\d+) frames""")
        private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS").withZone(ZoneId.systemDefault())

        /** D19 and ruling P15: a refused or unloadable calibration is dropped, not a failure. */
        private fun isCalibrationRefusal(code: String, message: String) =
            code == "calibrationMismatch" || code == "unsupportedCalibrationSchema" || message.startsWith("calibration: ")

        /** The report's framesUsed (top level, else under burst); a list of indices counts its length. */
        fun framesUsed(report: JsonElement?): Int? {
            val o = report as? JsonObject ?: return null
            val v = o["framesUsed"]?.takeUnless { it is JsonNull }
                ?: (o["burst"] as? JsonObject)?.get("framesUsed")
            return when (v) {
                is JsonArray -> v.size
                is JsonPrimitive -> v.intOrNull
                else -> null
            }
        }

        /** bracket.used; false when no long frame was present; null without a report. */
        fun longFrame(report: JsonElement?): Boolean? {
            val bracket = (report as? JsonObject)?.get("bracket") as? JsonObject ?: return null
            (bracket["used"] as? JsonPrimitive)?.booleanOrNull?.let { return it }
            return if ((bracket["present"] as? JsonPrimitive)?.booleanOrNull == false) false else null
        }
    }
}

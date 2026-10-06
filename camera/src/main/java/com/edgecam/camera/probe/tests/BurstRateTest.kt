package com.edgecam.camera.probe.tests

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import com.edgecam.camera.CameraFailure
import com.edgecam.camera.CaptureSettings
import com.edgecam.camera.probe.ProbeEnvironment
import com.edgecam.core.ProbeTestNames
import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import com.edgecam.core.probe.ProbeTest
import com.edgecam.core.verdicts.BurstRateOutcome
import com.edgecam.core.verdicts.BurstRateVerdict
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Frame rate the camera delivers for 30 frames at 1/100 s, RAW16 and RAW10, with and without a preview stream.
 * Frames are not copied or unpacked, so the rate is the camera's, not the app's.
 */
class BurstRateTest(private val env: ProbeEnvironment) : ProbeTest {
    override val name = ProbeTestNames.BURST_RATE
    override val timeoutMs = 120_000L

    private class Configuration(val outcome: BurstRateOutcome, val evidence: JsonElement, val note: String? = null)

    override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
        val raw16 = measure(cameraId, ImageFormat.RAW_SENSOR, withPreview = false)
        val raw16Preview = measure(cameraId, ImageFormat.RAW_SENSOR, withPreview = true)
        val raw10 = measure(cameraId, ImageFormat.RAW10, withPreview = false)
        val raw10Preview = measure(cameraId, ImageFormat.RAW10, withPreview = true)
        val defaultFormat = BurstRateVerdict.defaultFormat(raw16Preview.outcome, raw10Preview.outcome)
        val chosen = if (defaultFormat == "RAW10") raw10Preview else raw16Preview
        val evidence = JsonObject(
            mapOf(
                "raw16" to raw16.evidence,
                "raw16Preview" to raw16Preview.evidence,
                "raw10" to raw10.evidence,
                "raw10Preview" to raw10Preview.evidence,
                "defaultFormat" to JsonPrimitive(defaultFormat),
            ),
        )
        val reason = chosen.note
            ?: "$defaultFormat with preview: ${"%.1f".format(chosen.outcome.fps)} fps, ${chosen.outcome.dropped} dropped"
        return TestResult(chosen.outcome.verdict, reason = reason, evidence = evidence)
    }

    private suspend fun measure(cameraId: String, format: Int, withPreview: Boolean): Configuration {
        val characteristics = env.dumper.characteristics(cameraId)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val size = map?.getOutputSizes(format)?.maxByOrNull { it.width.toLong() * it.height }
            ?: return Configuration(
                NOT_WORKING,
                JsonObject(mapOf("skipped" to JsonPrimitive("format not advertised"))),
                note = "${formatName(format)} not advertised",
            )
        val settings = CaptureSettings(
            cameraId = cameraId,
            frameCount = FRAMES,
            format = format,
            size = size,
            manual = true,
            exposureTimeNs = EXPOSURE_NS,
            iso = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!.lower,
            frameDurationNs = map.getOutputMinFrameDuration(format, size),
            withPreview = withPreview,
            persist = false,
        )
        return try {
            val delivered = env.capturer.capture(settings).manifest.frames.filter { !it.dropped }
            val outcome = BurstRateVerdict.evaluate(delivered.map { it.sensorTimestampNs }, FRAMES)
            Configuration(
                outcome,
                JsonObject(
                    mapOf(
                        "fps" to JsonPrimitive(outcome.fps),
                        "dropped" to JsonPrimitive(outcome.dropped),
                        "verdict" to JsonPrimitive(verdictName(outcome.verdict)),
                        "frames" to JsonPrimitive(delivered.size),
                    ),
                ),
            )
        } catch (e: CameraFailure) {
            Configuration(
                NOT_WORKING,
                JsonObject(
                    mapOf(
                        "verdict" to JsonPrimitive(verdictName(Verdict.DOES_NOT_WORK)),
                        "errorCode" to (e.code?.let { JsonPrimitive(it) } ?: JsonNull),
                        "reason" to JsonPrimitive(e.message),
                    ),
                ),
                note = "${formatName(format)}${if (withPreview) " with preview" else ""} failed: ${e.message}",
            )
        }
    }

    private fun formatName(format: Int) = if (format == ImageFormat.RAW10) "RAW10" else "RAW16"

    private fun verdictName(verdict: Verdict) = when (verdict) {
        Verdict.WORKS -> "works"
        Verdict.DOES_NOT_WORK -> "does_not_work"
        Verdict.INCONCLUSIVE -> "inconclusive"
    }

    private companion object {
        const val FRAMES = 30
        const val EXPOSURE_NS = 10_000_000L
        val NOT_WORKING = BurstRateOutcome(fps = 0.0, dropped = 0, verdict = Verdict.DOES_NOT_WORK)
    }
}

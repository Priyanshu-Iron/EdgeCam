package com.edgecam.pipelinejni

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Status codes: ok, invalidInput, unsupportedCalibrationSchema, calibrationMismatch, budgetExceeded, internal. */
@Serializable data class PipelineStatus(val code: String, val message: String)

@Serializable data class ImageSize(val width: Int, val height: Int)

@Serializable data class GainMapInfo(val width: Int, val height: Int, val ratioMin: Double, val ratioMax: Double,
                                     val gamma: Double, val epsilonSdr: Double, val epsilonHdr: Double)

/** The bridge's resultJson (spec 5.2). Sizes are after rotation. */
@Serializable data class PipelineResult(val status: PipelineStatus, val finished: ImageSize? = null, val gainMap: GainMapInfo? = null,
                                        val linearAvailable: Boolean = false, val rotationDegrees: Int = 0,
                                        val timingsMs: Map<String, Double> = emptyMap(), val report: JsonElement? = null) {
    val ok: Boolean get() = status.code == "ok"

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** What a job reports when its result string could not be allocated. */
        val OUT_OF_MEMORY = PipelineResult(PipelineStatus("internal", "out of memory"))

        fun parse(text: String): PipelineResult = json.decodeFromString(serializer(), text)
    }
}

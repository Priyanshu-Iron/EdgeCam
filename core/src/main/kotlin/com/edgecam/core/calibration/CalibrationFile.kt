package com.edgecam.core.calibration

import kotlinx.serialization.Serializable

@Serializable data class CalDevice(val model: String, val buildFingerprint: String)

@Serializable data class CalSensor(
    val width: Int, val height: Int, val cfa: String, val whiteLevel: Int, val blackLevel: List<Double>,
)

@Serializable data class CalNoiseIso(
    val iso: Int, val exposureNs: Long, val a: List<Double>, val b: List<Double>, val signalRangeDn: List<Double>,
    val points: Int, val fitRmsRelative: Double, val fitQuality: String, val spatialCorrelationFactor: Double,
    val noiseShape: List<Double>, val halRatio: Double? = null,
)

@Serializable data class CalDarkCurrent(
    val iso: Int, val exposuresNs: List<Long>, val varianceDn2: List<List<Double>>, val meanOffsetDn: List<List<Double>>,
)

@Serializable data class CalNoise(val model: String, val isos: List<CalNoiseIso>, val darkCurrent: List<CalDarkCurrent>)

@Serializable data class CalHotPixels(
    val status: String, val reason: String? = null, val file: String? = null, val count: Int,
    val detectionSigma: Double, val isos: List<Int>, val maxExposureNs: Long,
)

@Serializable data class CalShading(
    val status: String, val reason: String? = null, val rawShadingApplied: Boolean? = null,
    val rawCornerToCentre: List<Double>? = null, val halMapCornerToCentre: List<Double>? = null, val iso: Int? = null,
    val file: String? = null, val gridWidth: Int, val gridHeight: Int,
)

@Serializable data class CalVerdict(val verdict: String, val reason: String? = null, val offCount: Int, val onCount: Int)

@Serializable data class CalSkipped(val item: String, val reason: String)

@Serializable data class CalColour(val status: String, val reason: String)

@Serializable data class CalibrationFile(
    val schemaVersion: Int, val cameraId: String, val createdAt: String, val toolVersion: String,
    val source: String, val runIds: List<String>, val device: CalDevice, val sensor: CalSensor,
    val channelOrder: String, val noise: CalNoise, val hotPixels: CalHotPixels, val shading: CalShading,
    val halHotPixelCorrection: CalVerdict, val colour: CalColour, val skipped: List<CalSkipped>,
)

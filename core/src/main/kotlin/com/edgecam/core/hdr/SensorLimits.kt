package com.edgecam.core.hdr

/** Exposure limits read from `CameraCharacteristics` at run time. */
data class SensorLimits(
    val exposureMinNs: Long,
    val exposureMaxNs: Long,
    val isoMin: Int,
    val isoMax: Int,
    val rawMinFrameDurationNs: Long,
    val boostSupported: Boolean,
    val boostMin: Int,
    val boostMax: Int,
)

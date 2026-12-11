package com.edgecam.core.night

import kotlinx.serialization.Serializable

@Serializable
enum class MotionSource { FLOW, GYRO, NONE }

/** Scene/camera motion in raw pixels per second. */
@Serializable
data class MotionEstimate(
    val speedPxPerS: Double, val source: MotionSource, val still: Boolean,
    val flowSubjectPxPerS: Double?, val flowGlobalPxPerS: Double?, val gyroPxPerS: Double?, val validFraction: Double,
)

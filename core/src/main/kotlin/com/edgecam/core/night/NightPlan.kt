package com.edgecam.core.night

import com.edgecam.core.CapturePlan
import com.edgecam.core.hdr.ExposurePart
import kotlinx.serialization.Serializable

@Serializable
data class NightPlan(
    val frame: ExposurePart, val frames: Int, val frameDurationNs: Long, val captureNs: Long,
    val tripod: Boolean, val motionLimited: Boolean, val exposureLimited: Boolean, val deficit: Double, val autoProduct: Double,
    val motion: MotionEstimate, val viewfinder: ExposurePart, val viewfinderFrameDurationNs: Long, val previewBoost: Int,
    val viewfinderDarker: Boolean, val style: BurstStyle = BurstStyle.NIGHT,
) : CapturePlan

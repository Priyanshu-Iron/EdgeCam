package com.edgecam.core.night

data class NightTuning(
    val targetMid: Double = 0.12,
    val highlightTarget: Double = 0.85,
    val clippedLimit: Double = 0.02,
    val clippedStepDown: Double = 0.5,
    val maxUnderStops: Double = 1.0,
    val blurBudgetPx: Double = 3.0,
    val minSpeedPxPerS: Double = 1.0,
    val handheldMaxExposureNs: Long = 333_333_333,
    val tripodMaxExposureNs: Long = 1_000_000_000,
    val handheldBudgetNs: Long = 3_000_000_000,
    val tripodBudgetNs: Long = 4_000_000_000,
    val equivalentFrames: Double = 6.0,
    val minFrames: Int = 3,
    val maxFrames: Int = 15,
    val hysteresisStops: Double = 1.0 / 3,
    val minUpdateIntervalNs: Long = 500_000_000,
    val meterEveryNthFrame: Int = 4,
)

package com.edgecam.core.calibration

object ExposureSolver {
    const val TOLERANCE = 0.4

    /** Exposure that moves a metered level to the target, clamped to [minNs], [maxNs]; null if the meter reading is unusable. */
    fun exposureFor(targetFraction: Double, meteredFraction: Double, meteredExposureNs: Long, minNs: Long, maxNs: Long): Long? {
        if (!meteredFraction.isFinite() || meteredFraction <= 0.0) return null
        val ns = Math.round(targetFraction / meteredFraction * meteredExposureNs)
        return ns.coerceIn(minNs, maxNs)
    }

    /** measured in [0.6, 1.4] x target. Multiplicative (no division), with a relative 1e-9 slack so the
     *  boundaries survive binary rounding (0.4 * 0.6 is not exactly 0.24). */
    fun withinTolerance(targetFraction: Double, measuredFraction: Double): Boolean {
        val slack = 1e-9
        return measuredFraction >= targetFraction * (1 - TOLERANCE) * (1 - slack) &&
            measuredFraction <= targetFraction * (1 + TOLERANCE) * (1 + slack)
    }

    fun route(exposureNs: Long, standardMaxNs: Long): ExposureRoute =
        if (exposureNs <= standardMaxNs) ExposureRoute.STANDARD else ExposureRoute.VENDOR_E
}

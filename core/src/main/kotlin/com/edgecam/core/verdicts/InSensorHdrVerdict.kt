package com.edgecam.core.verdicts

import com.edgecam.core.Verdict
import kotlin.math.abs

object InSensorHdrVerdict {
    private const val CHANGE_FRACTION = 0.10

    private const val REASON_FAILED = "session failed"
    private const val REASON_INVALID = "measurement invalid"
    private const val REASON_NO_EFFECT = "no effect"

    private fun differs(value: Double, baseline: Double): Boolean = abs(value - baseline) > CHANGE_FRACTION * abs(baseline)

    /** errorCode non-null: DOES_NOT_WORK "session failed". Non-finite statistics: INCONCLUSIVE "measurement invalid". Otherwise WORKS if mean or variance differs from baseline by more than 10%, or either flag is true; else DOES_NOT_WORK "no effect". */
    fun evaluate(
        errorCode: Int?,
        baselineMean: Double,
        mean: Double,
        baselineVariance: Double,
        variance: Double,
        whiteLevelChanged: Boolean,
        vendorHdrReported: Boolean,
    ): Pair<Verdict, String?> {
        if (errorCode != null) return Verdict.DOES_NOT_WORK to REASON_FAILED
        if (!baselineMean.isFinite() || !mean.isFinite() || !baselineVariance.isFinite() || !variance.isFinite()) {
            return Verdict.INCONCLUSIVE to REASON_INVALID
        }
        val works = whiteLevelChanged || vendorHdrReported ||
            differs(mean, baselineMean) || differs(variance, baselineVariance)
        return if (works) Verdict.WORKS to null else Verdict.DOES_NOT_WORK to REASON_NO_EFFECT
    }
}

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

    /**
     * Like [evaluate], but against two baselines (before and after the settings), in this order: errorCode non-null
     * DOES_NOT_WORK "session failed"; any non-finite number INCONCLUSIVE "measurement invalid"; baselines differing by
     * more than 10% in mean or variance INCONCLUSIVE "baseline not repeatable"; either flag WORKS; mean or variance
     * differing from the baselines' average by more than max(10%, 3 x the baselines' spread) WORKS; else
     * DOES_NOT_WORK "no effect".
     */
    fun evaluateWithRepeatability(
        errorCode: Int?,
        baselineMeans: Pair<Double, Double>,
        mean: Double,
        baselineVariances: Pair<Double, Double>,
        variance: Double,
        whiteLevelChanged: Boolean,
        vendorHdrReported: Boolean,
    ): Pair<Verdict, String?> {
        if (errorCode != null) return Verdict.DOES_NOT_WORK to REASON_FAILED
        val numbers = listOf(baselineMeans.first, baselineMeans.second, mean, baselineVariances.first, baselineVariances.second, variance)
        if (numbers.any { !it.isFinite() }) return Verdict.INCONCLUSIVE to REASON_INVALID
        val (m1, m2) = baselineMeans
        val (v1, v2) = baselineVariances
        val meanAverage = (m1 + m2) / 2
        val varianceAverage = (v1 + v2) / 2
        if (abs(m1 - m2) > CHANGE_FRACTION * abs(meanAverage) || abs(v1 - v2) > CHANGE_FRACTION * abs(varianceAverage)) {
            return Verdict.INCONCLUSIVE to REASON_UNREPEATABLE
        }
        if (whiteLevelChanged || vendorHdrReported) return Verdict.WORKS to null
        if (abs(mean - meanAverage) > maxOf(CHANGE_FRACTION * abs(meanAverage), SPREAD_FACTOR * abs(m1 - m2))) {
            return Verdict.WORKS to null
        }
        if (abs(variance - varianceAverage) > maxOf(CHANGE_FRACTION * abs(varianceAverage), SPREAD_FACTOR * abs(v1 - v2))) {
            return Verdict.WORKS to null
        }
        return Verdict.DOES_NOT_WORK to REASON_NO_EFFECT
    }

    private const val SPREAD_FACTOR = 3.0
    private const val REASON_UNREPEATABLE = "baseline not repeatable"
}

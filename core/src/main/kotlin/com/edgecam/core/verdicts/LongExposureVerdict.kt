package com.edgecam.core.verdicts

import com.edgecam.core.Verdict
import kotlin.math.abs

/** One ladder step: two frames at requestedNs, compared with a frame at referenceNs (half the step) shot at the same ISO. Signals are patch mean minus black level, in DN. */
data class ExposureStep(
    val requestedNs: Long,
    val reportedNs: Long,
    val frameGapNs: Long,
    val signal: Double,
    val referenceNs: Long,
    val referenceSignal: Double,
    val patchMeanFractionOfWhite: Double,
)

data class StepOutcome(val requestedNs: Long, val verdict: Verdict, val reason: String?)

data class LongExposureOutcome(val steps: List<StepOutcome>, val maxWorkingExposureNs: Long)

object LongExposureVerdict {
    const val REPORT_TOLERANCE = 0.05
    const val GAP_MIN_FRACTION = 0.95
    const val SIGNAL_TOLERANCE = 0.15
    const val MAX_PATCH_FRACTION = 0.80
    const val MIN_REFERENCE_SIGNAL_DN = 16.0

    private const val REASON_REPORTED = "reported exposure differs from request"
    private const val REASON_GAP = "frame spacing shorter than exposure"
    private const val REASON_SIGNAL = "signal did not scale with exposure"
    private const val REASON_BRIGHT = "scene too bright"
    private const val REASON_DARK = "scene too dark"
    private const val REASON_SHORTER = "shorter step did not work"
    private const val REASON_INVALID = "measurement invalid"

    /**
     * baseNs is the longest advertised exposure, which is taken as working. Steps are evaluated in ascending order; a
     * step can only work if every shorter step worked. requireReportedExposure = false skips the reported-exposure
     * check (for routes that do not drive the standard exposure key); every other check still applies in order.
     */
    fun evaluate(baseNs: Long, steps: List<ExposureStep>, requireReportedExposure: Boolean = true): LongExposureOutcome {
        var failed = false
        var inconclusive = false
        var maxWorking = baseNs
        val outcomes = steps.sortedBy { it.requestedNs }.map { step ->
            val outcome = when {
                failed -> StepOutcome(step.requestedNs, Verdict.DOES_NOT_WORK, REASON_SHORTER)
                inconclusive -> StepOutcome(step.requestedNs, Verdict.INCONCLUSIVE, REASON_SHORTER)
                else -> evaluateStep(step, requireReportedExposure)
            }
            when (outcome.verdict) {
                Verdict.DOES_NOT_WORK -> failed = true
                Verdict.INCONCLUSIVE -> inconclusive = true
                Verdict.WORKS -> maxWorking = step.requestedNs
            }
            outcome
        }
        return LongExposureOutcome(outcomes, maxWorking)
    }

    private fun evaluateStep(step: ExposureStep, requireReportedExposure: Boolean): StepOutcome {
        val t = step.requestedNs
        fun result(verdict: Verdict, reason: String?) = StepOutcome(t, verdict, reason)

        if (!step.patchMeanFractionOfWhite.isFinite() || step.patchMeanFractionOfWhite < 0.0) {
            return result(Verdict.INCONCLUSIVE, REASON_INVALID)
        }
        if (step.patchMeanFractionOfWhite > MAX_PATCH_FRACTION) {
            return result(Verdict.INCONCLUSIVE, REASON_BRIGHT)
        }
        val referenceUsable = step.referenceNs > 0 &&
            step.referenceSignal.isFinite() &&
            step.referenceSignal >= MIN_REFERENCE_SIGNAL_DN
        if (!referenceUsable) return result(Verdict.INCONCLUSIVE, REASON_DARK)
        if (requireReportedExposure && abs(step.reportedNs - t) > REPORT_TOLERANCE * t) {
            return result(Verdict.DOES_NOT_WORK, REASON_REPORTED)
        }
        if (step.frameGapNs < GAP_MIN_FRACTION * t) {
            return result(Verdict.DOES_NOT_WORK, REASON_GAP)
        }
        val expected = t.toDouble() / step.referenceNs
        val measured = step.signal / step.referenceSignal
        val scales = step.signal.isFinite() && abs(measured / expected - 1.0) <= SIGNAL_TOLERANCE
        return if (scales) result(Verdict.WORKS, null) else result(Verdict.DOES_NOT_WORK, REASON_SIGNAL)
    }
}

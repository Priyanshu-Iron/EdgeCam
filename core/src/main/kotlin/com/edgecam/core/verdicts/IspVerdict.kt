package com.edgecam.core.verdicts

import com.edgecam.core.Verdict

/** One entry per ISO and colour plane. varianceRatio is measured / predicted from the flat set (null if the flat set could not reach range). */
data class IsoPlaneMeasurement(
    val iso: Int,
    val plane: Int,
    val darkSignalDn: Double,
    val varianceRatio: Double?,
    val corrH: Double,
    val corrV: Double,
    val emptyBinShare: Double,
    val clippedBelowBlack: Boolean,
)

data class IspOutcome(
    val verdict: Verdict,
    val reason: String?,
    val denoisedIsos: List<Int>,
    val sharpenedIsos: List<Int>,
    val clippedIsos: List<Int>,
    val digitalGainFromIso: Int?,
)

object IspVerdict {
    const val MIN_VARIANCE_RATIO = 0.7
    const val CORRELATION_LIMIT = 0.05
    const val EMPTY_BIN_LIMIT = 0.20
    const val MAX_DARK_SIGNAL_DN = 19.0
    private const val SHADING_MIN_RATIO = 0.9

    private const val REASON_NONE = "no measurements"
    private const val REASON_INVALID = "measurement invalid"
    private const val REASON_DEGENERATE = "degenerate frames"
    private const val REASON_NOT_DARK = "dark frames are not dark"
    private const val REASON_DENOISED = "denoised"
    private const val REASON_SHARPENED = "sharpened"
    private const val REASON_CLIPPED = "clipped below black"

    private fun inconclusive(reason: String) = IspOutcome(
        verdict = Verdict.INCONCLUSIVE,
        reason = reason,
        denoisedIsos = emptyList(),
        sharpenedIsos = emptyList(),
        clippedIsos = emptyList(),
        digitalGainFromIso = null,
    )

    fun evaluate(measurements: List<IsoPlaneMeasurement>): IspOutcome {
        if (measurements.isEmpty()) return inconclusive(REASON_NONE)
        if (measurements.any { !it.darkSignalDn.isFinite() || !it.emptyBinShare.isFinite() }) {
            return inconclusive(REASON_INVALID)
        }
        if (measurements.any { !it.corrH.isFinite() || !it.corrV.isFinite() || it.varianceRatio?.isFinite() == false }) {
            return inconclusive(REASON_DEGENERATE)
        }
        if (measurements.any { it.darkSignalDn > MAX_DARK_SIGNAL_DN }) return inconclusive(REASON_NOT_DARK)

        fun isosWhere(test: (IsoPlaneMeasurement) -> Boolean): List<Int> =
            measurements.filter(test).map { it.iso }.distinct().sorted()

        val denoised = isosWhere {
            (it.varianceRatio ?: Double.MAX_VALUE) < MIN_VARIANCE_RATIO ||
                it.corrH > CORRELATION_LIMIT || it.corrV > CORRELATION_LIMIT
        }
        val sharpened = isosWhere { it.corrH < -CORRELATION_LIMIT || it.corrV < -CORRELATION_LIMIT }
        val clipped = isosWhere { it.clippedBelowBlack }
        val digitalGainFromIso = isosWhere { it.emptyBinShare > EMPTY_BIN_LIMIT }.firstOrNull()

        val effects = listOf(
            REASON_DENOISED to denoised,
            REASON_SHARPENED to sharpened,
            REASON_CLIPPED to clipped,
        ).filter { it.second.isNotEmpty() }
        val works = effects.isEmpty()
        return IspOutcome(
            verdict = if (works) Verdict.WORKS else Verdict.DOES_NOT_WORK,
            reason = if (works) null else effects.joinToString(", ") { it.first },
            denoisedIsos = denoised,
            sharpenedIsos = sharpened,
            clippedIsos = clipped,
            digitalGainFromIso = digitalGainFromIso,
        )
    }

    fun shadingApplied(cornerToCentreRatio: Double): Boolean = cornerToCentreRatio >= SHADING_MIN_RATIO
}

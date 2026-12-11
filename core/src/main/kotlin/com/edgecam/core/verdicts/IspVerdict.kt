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
    /** ISOs where at least one plane has no variance ratio: the flat set could not be measured there. */
    val unmeasuredIsos: List<Int> = emptyList(),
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
    private const val REASON_UNMEASURED = "flat set out of range at ISO"

    private fun inconclusive(reason: String, unmeasuredIsos: List<Int> = emptyList()) = IspOutcome(
        verdict = Verdict.INCONCLUSIVE,
        reason = reason,
        denoisedIsos = emptyList(),
        sharpenedIsos = emptyList(),
        clippedIsos = emptyList(),
        digitalGainFromIso = null,
        unmeasuredIsos = unmeasuredIsos,
    )

    /**
     * WORKS needs the temporal-noise check at every ISO (spec 4.5: an ISO that cannot reach the range is inconclusive),
     * so a set that would work with any ISO unmeasured is INCONCLUSIVE. Effects found at measured ISOs still give
     * DOES_NOT_WORK.
     */
    fun evaluate(measurements: List<IsoPlaneMeasurement>): IspOutcome {
        fun isosWhere(test: (IsoPlaneMeasurement) -> Boolean): List<Int> =
            measurements.filter(test).map { it.iso }.distinct().sorted()

        val unmeasured = isosWhere { it.varianceRatio == null }
        if (measurements.isEmpty()) return inconclusive(REASON_NONE)
        if (measurements.any { !it.darkSignalDn.isFinite() || !it.emptyBinShare.isFinite() }) {
            return inconclusive(REASON_INVALID, unmeasured)
        }
        if (measurements.any { !it.corrH.isFinite() || !it.corrV.isFinite() || it.varianceRatio?.isFinite() == false }) {
            return inconclusive(REASON_DEGENERATE, unmeasured)
        }
        if (measurements.any { it.darkSignalDn > MAX_DARK_SIGNAL_DN }) return inconclusive(REASON_NOT_DARK, unmeasured)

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
        val clean = effects.isEmpty()
        val verdict = when {
            !clean -> Verdict.DOES_NOT_WORK
            unmeasured.isNotEmpty() -> Verdict.INCONCLUSIVE
            else -> Verdict.WORKS
        }
        return IspOutcome(
            verdict = verdict,
            reason = when (verdict) {
                Verdict.DOES_NOT_WORK -> effects.joinToString(", ") { it.first }
                Verdict.INCONCLUSIVE -> "$REASON_UNMEASURED ${unmeasured.joinToString(", ")}"
                else -> null
            },
            denoisedIsos = denoised,
            sharpenedIsos = sharpened,
            clippedIsos = clipped,
            digitalGainFromIso = digitalGainFromIso,
            unmeasuredIsos = unmeasured,
        )
    }

    fun shadingApplied(cornerToCentreRatio: Double): Boolean = cornerToCentreRatio >= SHADING_MIN_RATIO
}

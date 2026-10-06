package com.edgecam.core.verdicts

import com.edgecam.core.Verdict
import kotlin.math.abs
import kotlin.math.max

enum class HotPixelFinding { HAL_CORRECTS_WHEN_ASKED, NO_DIFFERENCE, UNDETERMINED }

object HotPixelVerdict {
    private const val MIN_COUNT = 20L
    private const val MAX_DARK_SIGNAL_DN = IspVerdict.MAX_DARK_SIGNAL_DN

    private const val REASON_INVALID = "measurement invalid"
    private const val REASON_NOT_DARK = "dark frames are not dark"
    private const val REASON_FEW = "too few hot pixels to compare"
    private const val REASON_BETWEEN = "difference between thresholds"

    private fun undetermined(reason: String) = Triple(Verdict.INCONCLUSIVE, HotPixelFinding.UNDETERMINED, reason)

    /** darkSignalDn over 19.0 gives UNDETERMINED "dark frames are not dark". */
    fun evaluate(offCount: Int, onCount: Int, darkSignalDn: Double): Triple<Verdict, HotPixelFinding, String?> {
        require(offCount >= 0) { "offCount must be non-negative: $offCount" }
        require(onCount >= 0) { "onCount must be non-negative: $onCount" }
        if (!darkSignalDn.isFinite()) return undetermined(REASON_INVALID)
        if (darkSignalDn > MAX_DARK_SIGNAL_DN) return undetermined(REASON_NOT_DARK)

        val off = offCount.toLong()
        val on = onCount.toLong()
        return when {
            off >= MIN_COUNT && off >= 2 * on ->
                Triple(Verdict.WORKS, HotPixelFinding.HAL_CORRECTS_WHEN_ASKED, null)
            off >= MIN_COUNT && on >= MIN_COUNT && 5 * abs(off - on) <= max(off, on) ->
                Triple(Verdict.DOES_NOT_WORK, HotPixelFinding.NO_DIFFERENCE, null)
            off < MIN_COUNT && on < MIN_COUNT -> undetermined(REASON_FEW)
            else -> undetermined(REASON_BETWEEN)
        }
    }
}

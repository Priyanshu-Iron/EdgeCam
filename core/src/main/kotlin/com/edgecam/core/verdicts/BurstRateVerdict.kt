package com.edgecam.core.verdicts

import com.edgecam.core.Verdict

data class BurstRateOutcome(val fps: Double, val dropped: Int, val verdict: Verdict)

object BurstRateVerdict {
    const val MIN_FPS = 28.0
    const val LONG_INTERVAL_FACTOR = 1.5

    private val UNDECIDED = BurstRateOutcome(fps = 0.0, dropped = 0, verdict = Verdict.INCONCLUSIVE)

    /** fps = 1e9 / median interval. dropped = intervals over 1.5 x median, plus expectedFrames minus received. WORKS if fps >= 28.0 and dropped == 0. INCONCLUSIVE with fewer than 2 timestamps or a non-positive median interval. */
    fun evaluate(timestampsNs: List<Long>, expectedFrames: Int): BurstRateOutcome {
        if (timestampsNs.size < 2) return UNDECIDED
        val sorted = timestampsNs.sorted()
        val intervals = sorted.zipWithNext { a, b -> b - a }
        val median = intervals.sorted()[(intervals.size - 1) / 2]
        if (median <= 0L) return UNDECIDED
        val fps = 1e9 / median
        val longIntervals = intervals.count { it > LONG_INTERVAL_FACTOR * median }
        val missing = maxOf(0, expectedFrames - timestampsNs.size)
        val dropped = longIntervals + missing
        val verdict = if (fps >= MIN_FPS && dropped == 0) Verdict.WORKS else Verdict.DOES_NOT_WORK
        return BurstRateOutcome(fps, dropped, verdict)
    }

    /** "RAW16" if raw16WithPreview works; else "RAW10" if raw10WithPreview works; else "RAW16". */
    fun defaultFormat(raw16WithPreview: BurstRateOutcome, raw10WithPreview: BurstRateOutcome): String = when {
        raw16WithPreview.verdict == Verdict.WORKS -> "RAW16"
        raw10WithPreview.verdict == Verdict.WORKS -> "RAW10"
        else -> "RAW16"
    }
}

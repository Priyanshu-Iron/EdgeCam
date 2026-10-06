package com.edgecam.core.verdicts

import com.edgecam.core.Verdict

object ClockVerdict {
    private const val LIMIT_NS = 1_000_000_000L

    /** WORKS if both deltas are within one second. A range check, not abs, so Long.MIN_VALUE cannot overflow into a pass. */
    fun evaluate(cameraMinusNowNs: Long, gyroMinusNowNs: Long): Verdict {
        val range = -LIMIT_NS..LIMIT_NS
        return if (cameraMinusNowNs in range && gyroMinusNowNs in range) Verdict.WORKS else Verdict.DOES_NOT_WORK
    }
}

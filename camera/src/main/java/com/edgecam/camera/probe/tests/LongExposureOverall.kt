package com.edgecam.camera.probe.tests

import com.edgecam.core.Verdict
import com.edgecam.core.verdicts.StepOutcome

/** One configuration's ladder as the overall verdict needs it: its longest working exposure and the step it ended on. */
internal data class LadderSummary(val name: String, val maxWorkingExposureNs: Long, val lastStep: StepOutcome?)

internal data class OverallLongExposure(
    val verdict: Verdict,
    val reason: String?,
    val maxWorkingExposureNs: Long,
    val bestConfiguration: String,
    val limitedByScene: Boolean,
)

/**
 * The long exposure test's overall verdict from the configurations that ran, in run order (at least one).
 * WORKS if the longest working exposure exceeds [baseNs]; otherwise INCONCLUSIVE if any ladder ended on an
 * inconclusive step (reason "<configuration>: <step reason>", from the last such configuration) or the ladder is
 * empty; otherwise DOES_NOT_WORK. The best configuration is the first reaching the longest working exposure;
 * limitedByScene is true when its ladder ended on an inconclusive step.
 */
internal fun overallLongExposure(baseNs: Long, ladder: List<Long>, ladders: List<LadderSummary>): OverallLongExposure {
    require(ladders.isNotEmpty()) { "at least one configuration must have run" }
    val maxWorking = ladders.maxOf { it.maxWorkingExposureNs }
    val best = ladders.first { it.maxWorkingExposureNs == maxWorking }
    val limitedByScene = best.lastStep?.verdict == Verdict.INCONCLUSIVE
    val lastInconclusive = ladders.lastOrNull { it.lastStep?.verdict == Verdict.INCONCLUSIVE }
    val (verdict, reason) = when {
        maxWorking > baseNs -> Verdict.WORKS to "longest working exposure $maxWorking ns with configuration ${best.name}" +
            if (limitedByScene) "; longer not determined (${best.lastStep?.reason})" else ""
        lastInconclusive != null -> Verdict.INCONCLUSIVE to "${lastInconclusive.name}: ${lastInconclusive.lastStep?.reason}"
        ladder.isEmpty() -> Verdict.INCONCLUSIVE to "no ladder step above the advertised maximum"
        else -> Verdict.DOES_NOT_WORK to "no configuration exposed longer than the advertised $baseNs ns"
    }
    return OverallLongExposure(verdict, reason, maxWorking, best.name, limitedByScene)
}

package com.edgecam.camera.probe.tests

import kotlin.math.abs

/** The reference signal to judge a step with ([referenceSignal]), or why there is none ([reason]). */
internal data class ReferenceBracket(val referenceSignal: Double?, val reason: String?)

private const val BRACKET_TOLERANCE = 0.10

/**
 * A step's reference frames, shot before and after its long frames: their average when they agree within 10% of it;
 * "scene not steady" when they differ by more; "measurement invalid" when either is not finite.
 */
internal fun bracketReference(before: Double, after: Double): ReferenceBracket {
    if (!before.isFinite() || !after.isFinite()) return ReferenceBracket(null, "measurement invalid")
    val average = (before + after) / 2
    if (abs(before - after) > BRACKET_TOLERANCE * abs(average)) return ReferenceBracket(null, "scene not steady")
    return ReferenceBracket(average, null)
}

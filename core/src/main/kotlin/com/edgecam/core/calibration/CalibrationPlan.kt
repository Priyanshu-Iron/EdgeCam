package com.edgecam.core.calibration

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class SetKind {
    @SerialName("dark") DARK,
    @SerialName("ladder") LADDER,
    @SerialName("darkHq") DARK_HQ,
    @SerialName("flat") FLAT,
}

@Serializable
enum class ExposureRoute {
    @SerialName("standard") STANDARD,
    @SerialName("E") VENDOR_E,
}

@Serializable
enum class SetStatus {
    @SerialName("ok") OK,
    @SerialName("partial") PARTIAL,
    @SerialName("outOfRange") OUT_OF_RANGE,
    @SerialName("failed") FAILED,
}

/**
 * One planned capture set. [exposureNs] null means metered (flats); for those [route] is a
 * placeholder ([ExposureRoute.STANDARD]) and the real route is derived at capture time with [ExposureSolver.route].
 */
data class PlannedSet(
    val kind: SetKind,
    val iso: Int,
    val exposureNs: Long?,
    val route: ExposureRoute,
    val frames: Int,
    val targetFraction: Double? = null,
    val hotPixelMode: Int = 0,
)

object CalibrationPlan {
    val NOISE_ISOS = listOf(100, 200, 400, 800, 1600, 3200, 6400, 12800, 25600)
    val LADDER_ISOS = listOf(1600, 6400, 25600)
    val FLAT_LEVELS = listOf(0.15, 0.40, 0.75)
    const val DARK_EXPOSURE_NS = 10_000_000L
    const val LADDER_SHORT_NS = 100_000_000L
    const val LADDER_MID_NS = 1_000_000_000L
    const val NOISE_FRAMES = 4
    const val LADDER_FRAMES = 6
    const val HQ_ISO = 1600
    const val MIN_FRAMES_KEPT = 3

    fun isos(candidates: List<Int>, isoMin: Int, isoMax: Int): List<Int> =
        candidates.filter { it in isoMin..isoMax }

    /** Ascending, de-duplicated: 100 ms, standardMaxNs, 1 s, longestWorkingNs; none above longestWorkingNs; those above
     *  standardMaxNs are VENDOR_E and are dropped when vendorRouteE is false. */
    fun ladderExposures(standardMaxNs: Long, longestWorkingNs: Long, vendorRouteE: Boolean): List<Pair<Long, ExposureRoute>> =
        listOf(LADDER_SHORT_NS, standardMaxNs, LADDER_MID_NS, longestWorkingNs)
            .filter { it <= longestWorkingNs }
            .distinct()
            .sorted()
            .map { it to ExposureSolver.route(it, standardMaxNs) }
            .filter { vendorRouteE || it.second == ExposureRoute.STANDARD }

    /** Dark sets (each ISO, 10 ms), then ladder sets (each ladder ISO x each ladder exposure), then one DARK_HQ set
     *  (HQ_ISO clamped to the range, longest ladder exposure, hotPixelMode 2). */
    fun darkSession(isoMin: Int, isoMax: Int, standardMaxNs: Long, longestWorkingNs: Long, vendorRouteE: Boolean): List<PlannedSet> {
        val dark = isos(NOISE_ISOS, isoMin, isoMax).map {
            PlannedSet(SetKind.DARK, it, DARK_EXPOSURE_NS, ExposureSolver.route(DARK_EXPOSURE_NS, standardMaxNs), NOISE_FRAMES)
        }
        val exposures = ladderExposures(standardMaxNs, longestWorkingNs, vendorRouteE)
        val ladder = isos(LADDER_ISOS, isoMin, isoMax).flatMap { iso ->
            exposures.map { (ns, route) -> PlannedSet(SetKind.LADDER, iso, ns, route, LADDER_FRAMES) }
        }
        val hq = exposures.lastOrNull()?.let { (ns, route) ->
            PlannedSet(SetKind.DARK_HQ, HQ_ISO.coerceIn(isoMin, isoMax), ns, route, LADDER_FRAMES, hotPixelMode = 2)
        }
        return dark + ladder + listOfNotNull(hq)
    }

    /** Each ISO x each level, exposure metered. */
    fun flatSession(isoMin: Int, isoMax: Int): List<PlannedSet> =
        isos(NOISE_ISOS, isoMin, isoMax).flatMap { iso ->
            FLAT_LEVELS.map { PlannedSet(SetKind.FLAT, iso, null, ExposureRoute.STANDARD, NOISE_FRAMES, targetFraction = it) }
        }

    fun bytesNeeded(sets: List<PlannedSet>, bytesPerFrame: Long): Long = sets.sumOf { it.frames } * bytesPerFrame

    /** OK if saved == requested; PARTIAL if saved >= MIN_FRAMES_KEPT; else FAILED. */
    fun statusFor(framesRequested: Int, framesSaved: Int): SetStatus = when {
        framesSaved >= framesRequested -> SetStatus.OK
        framesSaved >= MIN_FRAMES_KEPT -> SetStatus.PARTIAL
        else -> SetStatus.FAILED
    }
}

package com.edgecam.core.night

import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.MeteringStats
import com.edgecam.core.hdr.SensorLimits
import com.edgecam.core.hdr.antiBanding
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class NightPlanner(
    private val limits: SensorLimits,
    private val tuning: NightTuning = NightTuning(),
    private val lightingHz: Int = 0,
) {
    private fun log2(x: Double) = ln(x) / ln(2.0)

    fun plan(stats: MeteringStats, current: ExposurePart, motion: MotionEstimate, maxFrames: Int = tuning.maxFrames): NightPlan {
        val t = tuning
        val still = motion.still
        val e0 = current.exposureNs.toDouble() * current.iso
        val eAuto = e0 * t.targetMid / stats.geoMeanMid
        val eHi = if (stats.clippedFraction > t.clippedLimit) e0 * t.clippedStepDown
        else e0 * t.highlightTarget / max(stats.p99Max, 1e-4)
        val eFrame = min(eAuto, eHi).coerceIn(eAuto / 2.0.pow(t.maxUnderStops), eAuto)

        val cap = min(if (still) t.tripodMaxExposureNs else t.handheldMaxExposureNs, limits.exposureMaxNs)
        val tMotion = Math.round(1e9 * t.blurBudgetPx / max(motion.speedPxPerS, t.minSpeedPxPerS))
        val tCap = min(cap, tMotion).coerceIn(limits.exposureMinNs, cap)
        val exp = Math.round((eFrame / limits.isoMin).coerceIn(limits.exposureMinNs.toDouble(), tCap.toDouble()))
        val isoExact = eFrame / exp
        val iso = Math.round(isoExact).coerceIn(limits.isoMin.toLong(), limits.isoMax.toLong()).toInt()
        val exposureLimited = Math.round(isoExact) > limits.isoMax
        val motionLimited = exp == tMotion && tMotion < cap

        val ePlan = exp * min(isoExact, limits.isoMax.toDouble())
        val deficit = eAuto / ePlan
        val frameDuration = max(exp, limits.rawMinFrameDurationNs)
        val budget = if (still) t.tripodBudgetNs else t.handheldBudgetNs
        val nBudget = budget / frameDuration
        val nWanted = ceil(t.equivalentFrames * deficit - 1e-6).toLong()
        val frames = min(min(nWanted, nBudget), maxFrames.toLong())
            .coerceIn(min(t.minFrames, maxFrames).toLong(), maxFrames.toLong()).toInt()

        val tVf = Math.round(
            (eAuto / limits.isoMin).coerceIn(limits.exposureMinNs.toDouble(), min(limits.rawMinFrameDurationNs, limits.exposureMaxNs).toDouble()),
        )
        val isoVf = Math.round(eAuto / tVf).coerceIn(limits.isoMin.toLong(), limits.isoMax.toLong()).toInt()
        val viewfinder = ExposurePart(tVf, isoVf).antiBanding(lightingHz, limits)
        val need = 100 * eAuto / viewfinder.product
        val boost = if (limits.boostSupported) Math.round(need).coerceIn(limits.boostMin.toLong(), limits.boostMax.toLong()).toInt() else 100
        val k = 2.0.pow(1.0 / 3)
        val darker = (!limits.boostSupported && need > 100 * k) || need > limits.boostMax * k

        return NightPlan(
            frame = ExposurePart(exp, iso), frames = frames, frameDurationNs = frameDuration, captureNs = frames * frameDuration,
            tripod = still, motionLimited = motionLimited, exposureLimited = exposureLimited, deficit = deficit, autoProduct = eAuto,
            motion = motion, viewfinder = viewfinder, viewfinderFrameDurationNs = limits.rawMinFrameDurationNs,
            previewBoost = boost, viewfinderDarker = darker,
        )
    }

    fun viewfinderChanged(new: NightPlan, current: NightPlan, nowNs: Long, lastChangeNs: Long): Boolean =
        abs(log2(new.viewfinder.product / current.viewfinder.product)) > tuning.hysteresisStops &&
            nowNs - lastChangeNs >= tuning.minUpdateIntervalNs
}

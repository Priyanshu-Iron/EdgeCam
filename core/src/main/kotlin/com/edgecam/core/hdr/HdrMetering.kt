package com.edgecam.core.hdr

import com.edgecam.core.CapturePlan
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Serializable
data class ExposurePart(val exposureNs: Long, val iso: Int) {
    val product: Double get() = exposureNs.toDouble() * iso
}

data class HdrTuning(
    val targetMid: Double = 0.12,
    val highlightTarget: Double = 0.85,
    val clippedLimit: Double = 0.01,
    val clippedStepDown: Double = 0.5,
    val maxUnderStops: Double = 3.0,
    val minLongRatio: Double = 2.0,
    val maxLongRatio: Double = 8.0,
    val keepLongRatio: Double = 1.5,
    val longCapFrames: Int = 2,
    val hysteresisStops: Double = 1.0 / 3,
    val minUpdateIntervalNs: Long = 500_000_000,
    val meterEveryNthFrame: Int = 4,
    val initialExposureNs: Long = 10_000_000,
)

data class HdrPlan(
    val base: ExposurePart,
    val long: ExposurePart?,
    val frameDurationNs: Long,
    val longFrameDurationNs: Long?,
    val autoProduct: Double,
    val underexposureStops: Double,
    val previewBoost: Int,
    val viewfinderDarker: Boolean,
    val exposureLimited: Boolean,
) : CapturePlan

class HdrMetering(private val limits: SensorLimits, private val tuning: HdrTuning = HdrTuning()) {
    private class Split(val part: ExposurePart, val limited: Boolean)

    private fun log2(x: Double) = ln(x) / ln(2.0)

    private fun split(e: Double, tCap: Long): Split {
        val cap = min(tCap, limits.exposureMaxNs)
        val t = (e / limits.isoMin).roundToLong().coerceIn(limits.exposureMinNs, max(limits.exposureMinNs, cap))
        val isoRaw = (e / t).roundToLong()
        val iso = isoRaw.coerceIn(limits.isoMin.toLong(), limits.isoMax.toLong()).toInt()
        return Split(ExposurePart(t, iso), isoRaw > limits.isoMax)
    }

    fun plan(stats: MeteringStats, current: ExposurePart, bracket: Boolean): HdrPlan {
        val e0 = current.product
        val eAuto = e0 * tuning.targetMid / stats.geoMeanMid
        val eHi = if (stats.clippedFraction > tuning.clippedLimit) e0 * tuning.clippedStepDown
        else e0 * tuning.highlightTarget / max(stats.p99Max, 1e-4)
        val eShort = min(eAuto, eHi).coerceIn(eAuto / 2.0.pow(tuning.maxUnderStops), eAuto)
        val base = split(eShort, limits.rawMinFrameDurationNs)
        val eAct = base.part.product
        val under = eAuto / eAct

        var long: ExposurePart? = null
        if (bracket && under >= tuning.minLongRatio) {
            val ratio = 2.0.pow(ceil(log2(under))).coerceIn(tuning.minLongRatio, tuning.maxLongRatio)
            val l = split(eAct * ratio, tuning.longCapFrames * limits.rawMinFrameDurationNs).part
            if (l.product / eAct >= tuning.keepLongRatio) long = l
        }

        val need = 100 * under
        val boost = if (limits.boostSupported) need.roundToInt().coerceIn(limits.boostMin, limits.boostMax) else 100
        val k = 2.0.pow(1.0 / 3)
        // Without the boost control the viewfinder runs at 100; boostMax is meaningless then (0 from the reader).
        val darker = if (limits.boostSupported) need > limits.boostMax * k else need > 100 * k
        return HdrPlan(
            base = base.part,
            long = long,
            frameDurationNs = limits.rawMinFrameDurationNs,
            longFrameDurationNs = long?.let { max(limits.rawMinFrameDurationNs, it.exposureNs) },
            autoProduct = eAuto,
            underexposureStops = log2(under),
            previewBoost = boost,
            viewfinderDarker = darker,
            exposureLimited = base.limited,
        )
    }

    /** null = keep the current plan (spec 6.1 step 7). */
    fun update(stats: MeteringStats, current: HdrPlan, bracket: Boolean, nowNs: Long, lastChangeNs: Long): HdrPlan? {
        val next = plan(stats, current.base, bracket)
        val stops = abs(log2(next.base.product / current.base.product))
        return if (stops > tuning.hysteresisStops && nowNs - lastChangeNs >= tuning.minUpdateIntervalNs) next else null
    }
}

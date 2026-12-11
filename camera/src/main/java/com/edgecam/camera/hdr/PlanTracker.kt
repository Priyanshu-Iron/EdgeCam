package com.edgecam.camera.hdr

import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.HdrMetering
import com.edgecam.core.hdr.HdrPlan
import com.edgecam.core.hdr.HdrTuning
import com.edgecam.core.hdr.MeteringStats
import com.edgecam.core.hdr.SensorLimits
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min

/**
 * The current ZSL plan (spec 6.1). Ring frames captured close to the plan's base exposure are counted; every
 * [HdrTuning.meterEveryNthFrame]-th one is metered. The first metering sets the plan with [HdrMetering.plan], later
 * ones go through [HdrMetering.update] (hysteresis). The frame's own exposure is the metering's starting point, so frames
 * still in flight from an earlier plan (more than [GATE_STOPS] away) are skipped. Not thread-safe: camera thread only.
 */
class PlanTracker(
    private val metering: HdrMetering,
    initial: HdrPlan,
    private val bracket: Boolean,
    private val tuning: HdrTuning = HdrTuning(),
) {
    var plan: HdrPlan = initial
        private set

    private var metered = false
    private var frozen = false
    private var counted = 0
    private var lastChangeNs = 0L

    /** Returns the new plan when this frame changed it, else null. [stats] is called only for a metered frame. */
    fun onBaseFrame(exposureNs: Long, iso: Int, nowNs: Long, stats: () -> MeteringStats): HdrPlan? {
        if (frozen) return null
        val actual = ExposurePart(exposureNs, iso)
        if (actual.product <= 0 || abs(ln(actual.product / plan.base.product) / ln(2.0)) > GATE_STOPS) return null
        counted++
        if (counted % tuning.meterEveryNthFrame != 0) return null
        val s = stats()
        val next = if (!metered) metering.plan(s, actual, bracket)
        else metering.update(s, plan.copy(base = actual), bracket, nowNs, lastChangeNs)
        metered = true
        if (next == null || next == plan) return null
        plan = next
        lastChangeNs = nowNs
        counted = 0
        return next
    }

    /** Test hook: sets [plan] and stops metering for the rest of the session. */
    fun force(plan: HdrPlan) {
        this.plan = plan
        frozen = true
    }

    companion object {
        /** Frames further than this from the plan's base exposure x ISO are not metered (D25's hysteresis is 1/3 stop). */
        const val GATE_STOPS = 0.25

        /** Spec 6.1 Start: [HdrTuning.initialExposureNs] capped at the RAW minimum frame duration, minimum ISO, no long frame. */
        fun initialPlan(limits: SensorLimits, tuning: HdrTuning): HdrPlan {
            val base = ExposurePart(
                min(tuning.initialExposureNs, limits.rawMinFrameDurationNs).coerceIn(limits.exposureMinNs, limits.exposureMaxNs),
                limits.isoMin,
            )
            return HdrPlan(
                base = base,
                long = null,
                frameDurationNs = limits.rawMinFrameDurationNs,
                longFrameDurationNs = null,
                autoProduct = base.product,
                underexposureStops = 0.0,
                previewBoost = if (limits.boostSupported) 100.coerceIn(limits.boostMin, limits.boostMax) else 100,
                viewfinderDarker = false,
                exposureLimited = false,
            )
        }
    }
}

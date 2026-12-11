package com.edgecam.camera.hdr

import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.LongFrameRatio
import com.edgecam.core.hdr.RingEntry

/**
 * Final review I1: whether a shot takes and keeps its long frame. The long frame is planned for the plan's base
 * exposure, but the base frames come at the ring's exposure, which lags a plan change by a few frames; the pipeline
 * refuses a long/base ratio below minRatio, so such a long frame is never taken (or is dropped) and the shot carries
 * a "long frame dropped: ..." warning instead of losing the photo.
 */
internal object LongFrameGate {
    sealed interface Start {
        data object Request : Start
        data class Skip(val warning: String) : Start

        /** No long frame planned, bracketing off, or an empty ring (the shot fails with "no frames" anyway). */
        data object None : Start
    }

    /** At the press: [target] is the ring frame the selection will match ([ZslEngine.target]). */
    fun atPress(planLong: ExposurePart?, bracket: Boolean, target: RingEntry?, minRatio: Double): Start {
        if (planLong == null || !bracket || target == null) return Start.None
        val warning = LongFrameRatio.check(planLong, target.exposureNs, target.iso, minRatio)
        return if (warning != null) Start.Skip(warning) else Start.Request
    }

    /** After collect: null keeps [long]; else the warning, and the caller releases the long frame. */
    fun afterCollect(long: RingEntry?, newestBase: RingEntry?, minRatio: Double): String? {
        if (long == null || newestBase == null) return null
        return LongFrameRatio.check(ExposurePart(long.exposureNs, long.iso), newestBase.exposureNs, newestBase.iso, minRatio)
    }
}

package com.edgecam.core.night

import kotlin.math.ceil

class MotionEstimator(private val tuning: MotionTuning, private val oisResidual: Double) {
    private val histTs = ArrayList<Long>()
    private val histSpeed = ArrayList<Double>()
    private var last: MotionEstimate = MotionEstimate(tuning.fallbackSpeedPxPerS, MotionSource.NONE, false, null, null, null, 0.0)

    fun current(): MotionEstimate = last

    fun update(flow: FlowEstimate?, flowTimestampNs: Long, gyroPxPerS: Double?): MotionEstimate {
        if (flow != null) {
            histTs.add(flowTimestampNs)
            histSpeed.add(flow.subjectSpeedPxPerS)
        }
        while (histTs.size > tuning.historySize) { histTs.removeAt(0); histSpeed.removeAt(0) }
        val live = ArrayList<Double>()
        for (i in histTs.indices) if (flowTimestampNs - histTs[i] <= tuning.historyWindowNs) live.add(histSpeed[i])
        val still = gyroPxPerS != null && gyroPxPerS <= tuning.stillSpeedPxPerS &&
            (flow == null || flow.globalSpeedPxPerS <= tuning.stillSpeedPxPerS)
        val speed: Double
        val source: MotionSource
        if (live.isNotEmpty()) {
            live.sort()
            val idx = (ceil(tuning.historyPercentile * live.size).toInt() - 1).coerceIn(0, live.size - 1)
            speed = live[idx]; source = MotionSource.FLOW
        } else if (gyroPxPerS != null) {
            speed = if (still) tuning.minSpeedPxPerS else gyroPxPerS * oisResidual; source = MotionSource.GYRO
        } else {
            speed = tuning.fallbackSpeedPxPerS; source = MotionSource.NONE
        }
        last = MotionEstimate(speed, source, still, flow?.subjectSpeedPxPerS, flow?.globalSpeedPxPerS, gyroPxPerS, flow?.validFraction ?: 0.0)
        return last
    }
}

package com.edgecam.camera.hdr

import android.hardware.camera2.CameraMetadata
import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.HdrPlan
import java.nio.ByteBuffer

/**
 * Every capture-request control the ZSL session sets (decision D6). There is deliberately no OIS entry: the session
 * never sets LENS_OPTICAL_STABILIZATION_MODE (OIS works by default).
 */
enum class ZslControl {
    CONTROL_MODE,
    CONTROL_AE_MODE,
    SENSOR_EXPOSURE_TIME,
    SENSOR_SENSITIVITY,
    SENSOR_FRAME_DURATION,
    CONTROL_AWB_MODE,
    CONTROL_AF_MODE,
    NOISE_REDUCTION_MODE,
    EDGE_MODE,
    HOT_PIXEL_MODE,
    STATISTICS_LENS_SHADING_MAP_MODE,
    CONTROL_POST_RAW_SENSITIVITY_BOOST,
}

/** The control values of the ZSL repeating request and of the long-frame request, as plain data (applied by [ZslSession]). */
object ZslRequests {
    fun repeating(plan: HdrPlan, boostSupported: Boolean): Map<ZslControl, Number> =
        controls(plan.base, plan.frameDurationNs, plan.previewBoost, boostSupported)

    /** Null when the plan has no long frame. */
    fun long(plan: HdrPlan, boostSupported: Boolean): Map<ZslControl, Number>? {
        val long = plan.long ?: return null
        return controls(long, plan.longFrameDurationNs ?: plan.frameDurationNs, plan.previewBoost, boostSupported)
    }

    private fun controls(exposure: ExposurePart, frameDurationNs: Long, boost: Int, boostSupported: Boolean): Map<ZslControl, Number> =
        buildMap {
            put(ZslControl.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            put(ZslControl.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            put(ZslControl.SENSOR_EXPOSURE_TIME, exposure.exposureNs)
            put(ZslControl.SENSOR_SENSITIVITY, exposure.iso)
            put(ZslControl.SENSOR_FRAME_DURATION, frameDurationNs)
            put(ZslControl.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            put(ZslControl.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            put(ZslControl.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
            put(ZslControl.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
            put(ZslControl.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_OFF)
            put(ZslControl.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_OFF)
            if (boostSupported) put(ZslControl.CONTROL_POST_RAW_SENSITIVITY_BOOST, boost)
        }
}

/** Copies a RAW16 plane into a buffer without row padding. */
object RowCompactor {
    /**
     * Copies [height] rows of [rowBytes] from [src] (rows [rowStride] apart, from position 0) into [dst] from index 0.
     * [src]'s position and limit are left alone. Throws IllegalStateException if the layout does not fit.
     */
    fun copy(src: ByteBuffer, rowStride: Int, rowBytes: Int, height: Int, dst: ByteBuffer) {
        check(rowStride >= rowBytes) { "row stride $rowStride is less than the $rowBytes bytes of one row" }
        val need = rowStride.toLong() * (height - 1) + rowBytes
        check(src.capacity() >= need) { "plane holds ${src.capacity()} bytes, needs $need" }
        check(dst.capacity() >= rowBytes.toLong() * height) { "buffer holds ${dst.capacity()} bytes, needs ${rowBytes.toLong() * height}" }
        val s = src.duplicate()
        val d = dst.duplicate()
        d.clear()
        if (rowStride == rowBytes) {
            s.limit(rowBytes * height)
            s.position(0)
            d.put(s)
            return
        }
        for (row in 0 until height) {
            s.limit(row * rowStride + rowBytes)
            s.position(row * rowStride)
            d.put(s)
        }
    }
}

/** A tap-to-focus region in active-array pixels. */
object AfRegion {
    /**
     * [x], [y] in 0..1 of the active array (sensor orientation; the UI maps view taps into it). A square of a tenth of
     * the shorter side, centred on the point and moved inside the array. Returns left, top, width, height.
     */
    fun rect(x: Float, y: Float, activeWidth: Int, activeHeight: Int): IntArray {
        val side = minOf(activeWidth, activeHeight) / 10
        val left = (x.coerceIn(0f, 1f) * activeWidth - side / 2f).toInt().coerceIn(0, activeWidth - side)
        val top = (y.coerceIn(0f, 1f) * activeHeight - side / 2f).toInt().coerceIn(0, activeHeight - side)
        return intArrayOf(left, top, side, side)
    }
}

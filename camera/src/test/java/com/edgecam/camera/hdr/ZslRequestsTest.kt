package com.edgecam.camera.hdr

import android.hardware.camera2.CameraMetadata
import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.HdrPlan
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class ZslRequestsTest {
    private val plan = HdrPlan(
        base = ExposurePart(5_000_000, 400),
        long = ExposurePart(20_000_000, 400),
        frameDurationNs = 33_333_333,
        longFrameDurationNs = 33_333_333,
        autoProduct = 1.6e10,
        underexposureStops = 3.0,
        previewBoost = 800,
        viewfinderDarker = false,
        exposureLimited = false,
    )

    private val fixed = mapOf<ZslControl, Number>(
        ZslControl.CONTROL_MODE to CameraMetadata.CONTROL_MODE_AUTO,
        ZslControl.CONTROL_AE_MODE to CameraMetadata.CONTROL_AE_MODE_OFF,
        ZslControl.CONTROL_AWB_MODE to CameraMetadata.CONTROL_AWB_MODE_AUTO,
        ZslControl.CONTROL_AF_MODE to CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
        ZslControl.NOISE_REDUCTION_MODE to CameraMetadata.NOISE_REDUCTION_MODE_OFF,
        ZslControl.EDGE_MODE to CameraMetadata.EDGE_MODE_OFF,
        ZslControl.HOT_PIXEL_MODE to CameraMetadata.HOT_PIXEL_MODE_OFF,
        ZslControl.STATISTICS_LENS_SHADING_MAP_MODE to CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_OFF,
    )

    @Test
    fun repeating_hasTheD6Controls_planExposure_andBoostWhenSupported() {
        assertEquals(
            fixed + mapOf<ZslControl, Number>(
                ZslControl.SENSOR_EXPOSURE_TIME to 5_000_000L,
                ZslControl.SENSOR_SENSITIVITY to 400,
                ZslControl.SENSOR_FRAME_DURATION to 33_333_333L,
                ZslControl.CONTROL_POST_RAW_SENSITIVITY_BOOST to 800,
            ),
            ZslRequests.repeating(plan, boostSupported = true),
        )
        assertFalse(ZslControl.CONTROL_POST_RAW_SENSITIVITY_BOOST in ZslRequests.repeating(plan, boostSupported = false))
    }

    @Test
    fun long_hasTheSameControlsWithTheLongExposure() {
        assertEquals(
            fixed + mapOf<ZslControl, Number>(
                ZslControl.SENSOR_EXPOSURE_TIME to 20_000_000L,
                ZslControl.SENSOR_SENSITIVITY to 400,
                ZslControl.SENSOR_FRAME_DURATION to 33_333_333L,
                ZslControl.CONTROL_POST_RAW_SENSITIVITY_BOOST to 800,
            ),
            ZslRequests.long(plan, boostSupported = true),
        )
        assertNull(ZslRequests.long(plan.copy(long = null, longFrameDurationNs = null), boostSupported = true))
    }

    @Test
    fun noControlTouchesOis() {
        assertTrue(ZslControl.entries.none { "STABILIZATION" in it.name })
    }
}

package com.edgecam.camera.probe

import com.edgecam.camera.Roles
import com.edgecam.camera.probe.tests.BurstRateTest
import com.edgecam.camera.probe.tests.ClockCheckTest
import com.edgecam.camera.probe.tests.FullResRawTest
import com.edgecam.camera.probe.tests.HotPixelTest
import com.edgecam.camera.probe.tests.InSensorHdrTest
import com.edgecam.camera.probe.tests.IspProcessingTest
import com.edgecam.camera.probe.tests.LongExposureTest
import com.edgecam.camera.probe.tests.OisCaptureTest
import com.edgecam.camera.probe.tests.TemperatureAccessTest
import com.edgecam.core.probe.ProbeTest

object ProbeTests {
    /**
     * The tests that exist for [cameraId], in run order. Main camera: clockCheck, temperatureAccess, burstRate,
     * longExposure, inSensorHdr, rawIsClean, halHotPixelCorrection, fullResRaw, ois. Ultrawide: clockCheck, burstRate, longExposure. Any other camera: none.
     */
    fun forCamera(env: ProbeEnvironment, cameraId: String, roles: Roles): List<ProbeTest> = when (cameraId) {
        roles.main -> listOf(
            ClockCheckTest(env), TemperatureAccessTest(env), BurstRateTest(env), LongExposureTest(env), InSensorHdrTest(env),
            IspProcessingTest(env), HotPixelTest(env), FullResRawTest(env), OisCaptureTest(env),
        )
        roles.ultrawide -> listOf(ClockCheckTest(env), BurstRateTest(env), LongExposureTest(env))
        else -> emptyList()
    }
}

package com.edgecam.camera.probe

import com.edgecam.camera.Roles
import com.edgecam.camera.probe.tests.BurstRateTest
import com.edgecam.camera.probe.tests.ClockCheckTest
import com.edgecam.camera.probe.tests.TemperatureAccessTest
import com.edgecam.core.probe.ProbeTest

object ProbeTests {
    /**
     * The tests that exist for [cameraId], in run order. Main camera: clockCheck, temperatureAccess, burstRate.
     * Ultrawide: clockCheck, burstRate. Any other camera: none. Later tasks append the scene tests.
     */
    fun forCamera(env: ProbeEnvironment, cameraId: String, roles: Roles): List<ProbeTest> = when (cameraId) {
        roles.main -> listOf(ClockCheckTest(env), TemperatureAccessTest(env), BurstRateTest(env))
        roles.ultrawide -> listOf(ClockCheckTest(env), BurstRateTest(env))
        else -> emptyList()
    }
}

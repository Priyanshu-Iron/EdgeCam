package com.edgecam.camera.probe

import android.content.Context
import com.edgecam.camera.BurstCapturer
import com.edgecam.camera.CharacteristicsDumper
import com.edgecam.camera.GyroRecorder
import com.edgecam.camera.ThermalMonitor
import com.edgecam.core.ProfileStore

/** Everything a probe test may use. The owner starts and stops [gyro] and [thermal]. */
class ProbeEnvironment(
    val context: Context,
    val dumper: CharacteristicsDumper,
    val capturer: BurstCapturer,
    val gyro: GyroRecorder,
    val thermal: ThermalMonitor,
    val profiles: ProfileStore,
)

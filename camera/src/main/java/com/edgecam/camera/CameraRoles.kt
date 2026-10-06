package com.edgecam.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata

data class Roles(val main: String, val ultrawide: String?, val front: String?)

object CameraRoles {
    /** main = back camera with the largest physical sensor area; ultrawide = the other back camera with the shortest focal length. */
    fun resolve(dumper: CharacteristicsDumper): Roles {
        val byFacing = dumper.cameraIds().groupBy { dumper.characteristics(it).get(CameraCharacteristics.LENS_FACING) }
        val back = byFacing[CameraMetadata.LENS_FACING_BACK].orEmpty()
        check(back.isNotEmpty()) { "no back-facing camera" }
        val main = back.maxBy { sensorArea(dumper, it) }
        val ultrawide = (back - main).minByOrNull { shortestFocalLength(dumper, it) }
        val front = byFacing[CameraMetadata.LENS_FACING_FRONT].orEmpty().maxByOrNull { sensorArea(dumper, it) }
        return Roles(main, ultrawide, front)
    }

    private fun sensorArea(dumper: CharacteristicsDumper, id: String): Float =
        dumper.characteristics(id).get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.let { it.width * it.height } ?: 0f

    private fun shortestFocalLength(dumper: CharacteristicsDumper, id: String): Float =
        dumper.characteristics(id).get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: Float.MAX_VALUE
}

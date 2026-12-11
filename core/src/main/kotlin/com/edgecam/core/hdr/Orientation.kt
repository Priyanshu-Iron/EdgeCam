package com.edgecam.core.hdr

object Orientation {
    /** Nearest multiple of 90 in [0, 360); unknown (-1) gives 0. */
    fun roundToQuadrant(degrees: Int): Int = Math.floorMod(Math.floorDiv(degrees + 45, 90) * 90, 360)

    fun jpegRotation(sensorOrientation: Int, deviceOrientation: Int, backFacing: Boolean): Int {
        val d = roundToQuadrant(deviceOrientation)
        return if (backFacing) (sensorOrientation + d) % 360 else Math.floorMod(sensorOrientation - d, 360)
    }

    fun iconRotation(deviceOrientation: Int): Int = (360 - roundToQuadrant(deviceOrientation)) % 360
}

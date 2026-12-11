package com.edgecam.core.hdr

import kotlin.test.Test
import kotlin.test.assertEquals

class OrientationTest {
    @Test
    fun quadrants() {
        assertEquals(listOf(0, 90, 90, 0, 0), listOf(44, 45, 134, 316, -1).map { Orientation.roundToQuadrant(it) })
    }

    @Test
    fun jpegRotation() {
        assertEquals(90, Orientation.jpegRotation(90, 0, true))
        assertEquals(180, Orientation.jpegRotation(90, 90, true))
        assertEquals(0, Orientation.jpegRotation(90, 270, true))
        assertEquals(180, Orientation.jpegRotation(270, 90, false))
        assertEquals(90, Orientation.jpegRotation(90, 44, true))
    }

    @Test
    fun icons() {
        assertEquals(270, Orientation.iconRotation(90))
        assertEquals(90, Orientation.iconRotation(270))
        assertEquals(0, Orientation.iconRotation(0))
    }
}

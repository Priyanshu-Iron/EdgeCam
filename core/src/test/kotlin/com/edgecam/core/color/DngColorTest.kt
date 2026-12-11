package com.edgecam.core.color

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DngColorTest {
    @Test
    fun matrix() {
        val r = listOf(139 to 128, -55 to 128, -14 to 128, -55 to 128, 153 to 128, 24 to 128, -18 to 128, 28 to 128, 79 to 128)
        val m = DngColor.matrix(r)
        assertEquals(9, m.size)
        assertEquals(1.0859375, m.first())
        assertEquals(0.6171875, m.last())
    }

    @Test
    fun crop() {
        assertEquals(listOf(8, 8) to listOf(4080, 3056), DngColor.crop(4096, 3072))
        assertEquals(listOf(0, 0) to listOf(16, 16), DngColor.crop(16, 16))
    }

    @Test
    fun uniqueModel() =
        assertEquals("motorola edge 70-motorola-motorola", DngColor.uniqueCameraModel("motorola edge 70", "motorola", "motorola"))

    @Test
    fun json() {
        val info = DngColorInfo(null, listOf(1.0), null, null, 17, 21, listOf(8, 8), listOf(4080, 3056), "m", "mo", "u")
        val t = DngColor.toJson(info)
        assertTrue("\"forwardMatrix2\":null" in t, t)
    }
}

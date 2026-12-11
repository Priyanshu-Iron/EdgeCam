package com.edgecam.camera.hdr

import com.edgecam.core.hdr.SensorLimits
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.Test

class ReadersLogicTest {
    @Test
    fun sensorLimits_boostNeedsBothTheRangeAndTheRequestKey() {
        val base = SensorLimitsReader.limits(18_500L to 250_000_000L, 100 to 25_600, 33_333_333, 100 to 3199, boostKeyAvailable = true)
        assertEquals(SensorLimits(18_500, 250_000_000, 100, 25_600, 33_333_333, true, 100, 3199), base)
        val noKey = SensorLimitsReader.limits(18_500L to 250_000_000L, 100 to 25_600, 33_333_333, 100 to 3199, boostKeyAvailable = false)
        assertEquals(base.copy(boostSupported = false), noKey)
        val noRange = SensorLimitsReader.limits(18_500L to 250_000_000L, 100 to 25_600, 33_333_333, null, boostKeyAvailable = true)
        assertEquals(base.copy(boostSupported = false, boostMin = 100, boostMax = 100), noRange)
    }

    @Test
    fun sensorLimits_missingRangesOrFrameDurationAreErrors() {
        assertFailsWith<IllegalStateException> { SensorLimitsReader.limits(null, 100 to 200, 1, null, false) }
        assertFailsWith<IllegalStateException> { SensorLimitsReader.limits(1L to 2L, null, 1, null, false) }
        assertFailsWith<IllegalStateException> { SensorLimitsReader.limits(1L to 2L, 100 to 200, 0, null, false) }
    }

    @Test
    fun dngColor_buildsTheInfoWithCropAndModel() {
        val identity = listOf(1 to 1, 0 to 1, 0 to 1, 0 to 1, 1 to 1, 0 to 1, 0 to 1, 0 to 1, 1 to 2)
        val info = DngColorReader.info(identity, null, identity, null, 21, null, 4000, 3000, "motorola", "edge 70", "motorola")
        assertEquals(listOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.5), info.colorMatrix1)
        assertEquals(null, info.colorMatrix2)
        assertEquals(21, info.calibrationIlluminant1)
        assertEquals(0, info.calibrationIlluminant2)
        assertEquals(listOf(8, 8), info.defaultCropOrigin)
        assertEquals(listOf(3984, 2984), info.defaultCropSize)
        assertEquals("motorola", info.make)
        assertEquals("edge 70", info.model)
        assertEquals("edge 70-motorola-motorola", info.uniqueCameraModel)
    }

    @Test
    fun rowCompactor_dropsRowPadding() {
        // 3 pixels per row (6 bytes) in rows of 8 bytes; the last row is not padded.
        val src = ByteBuffer.allocate(8 + 8 + 6)
        for (i in 0 until src.capacity()) src.put(i, i.toByte())
        src.position(0)
        val dst = ByteBuffer.allocateDirect(18).order(ByteOrder.LITTLE_ENDIAN)
        RowCompactor.copy(src, rowStride = 8, rowBytes = 6, height = 3, dst = dst)
        val out = ByteArray(18).also { dst.duplicate().apply { position(0) }.get(it) }
        assertContentEquals(byteArrayOf(0, 1, 2, 3, 4, 5, 8, 9, 10, 11, 12, 13, 16, 17, 18, 19, 20, 21), out)
        assertEquals(0, src.position(), "the source position is left alone")
        assertFailsWith<IllegalStateException> { RowCompactor.copy(src, rowStride = 4, rowBytes = 6, height = 3, dst = dst) }
        assertFailsWith<IllegalStateException> { RowCompactor.copy(src, 8, 6, 3, ByteBuffer.allocateDirect(17)) }
    }

    @Test
    fun afRegion_isATenthOfTheShorterSide_clampedInsideTheArray() {
        assertContentEquals(intArrayOf(1850, 1350, 300, 300), AfRegion.rect(0.5f, 0.5f, 4000, 3000))
        assertContentEquals(intArrayOf(0, 0, 300, 300), AfRegion.rect(0f, 0f, 4000, 3000))
        assertContentEquals(intArrayOf(3700, 2700, 300, 300), AfRegion.rect(1f, 1f, 4000, 3000))
    }
}

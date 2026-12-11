package com.edgecam.camera.hdr

import android.hardware.camera2.CameraMetadata
import com.edgecam.core.hdr.PreviewSize
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import org.junit.Test

/** The public size API (ZslHdrCamera.rawSize / previewSize) makes the same choices the session and open() use. */
class StreamSizesTest {
    private val raw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW
    private val backward = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE

    @Test
    fun rawSizeIsTheStreamSizeOfARawCapableCamera() {
        var calls = 0
        assertEquals(4096 to 3072, ZslHdrCamera.rawSizeOf(intArrayOf(backward, raw)) { calls++; 4096 to 3072 })
        assertEquals(1, calls)
    }

    @Test
    fun rawSizeIsNullWithoutTheCapabilityOrWithoutSizes() {
        var calls = 0
        assertNull(ZslHdrCamera.rawSizeOf(intArrayOf(backward)) { calls++; 1 to 1 })
        assertNull(ZslHdrCamera.rawSizeOf(null) { calls++; 1 to 1 })
        assertEquals(0, calls)
        // BurstCapturer.streamSize throws IllegalArgumentException when the format has no sizes.
        assertNull(ZslHdrCamera.rawSizeOf<Pair<Int, Int>>(intArrayOf(raw)) { throw IllegalArgumentException("no RAW") })
    }

    @Test
    fun previewSizeIsPreviewSizeChoose() {
        val sizes = listOf(4000 to 3000, 1920 to 1440, 1920 to 1080, 1440 to 1080, 640 to 480)
        assertEquals(PreviewSize.choose(sizes), ZslHdrCamera.previewSizeOf(sizes))
        assertEquals(1920 to 1440, ZslHdrCamera.previewSizeOf(sizes))
        assertFailsWith<IllegalArgumentException> { ZslHdrCamera.previewSizeOf(emptyList()) }
    }
}

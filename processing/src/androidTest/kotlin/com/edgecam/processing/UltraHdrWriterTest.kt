package com.edgecam.processing

import android.graphics.BitmapFactory
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.edgecam.core.jpeg.UltraHdrInspector
import com.edgecam.pipelinejni.GainMapInfo
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Runs on the phone in Task 15: the platform encoder writes an Ultra HDR JPEG whose gain map decodes back. */
@RunWith(AndroidJUnit4::class)
class UltraHdrWriterTest {
    @Test
    fun encodesGainMap() {
        assumeTrue("Gainmap needs API 34", Build.VERSION.SDK_INT >= 34)
        val w = 256
        val h = 192
        val rgba = ByteBuffer.allocateDirect(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            rgba.put((x * 255 / (w - 1)).toByte()); rgba.put((y * 255 / (h - 1)).toByte()); rgba.put(128.toByte()); rgba.put(255.toByte())
        }
        rgba.rewind()
        val gw = 64
        val gh = 48
        val gain = ByteBuffer.allocateDirect(gw * gh)
        for (i in 0 until gw * gh) gain.put((i * 255 / (gw * gh - 1)).toByte())
        gain.rewind()
        val info = GainMapInfo(gw, gh, 1.0, 4.0, 1.0, 1.0 / 64, 1.0 / 64)

        val bytes = PlatformUltraHdrWriter().encode(rgba, w, h, gain, info).bytes

        assertTrue(UltraHdrInspector.inspect(bytes).isUltraHdr, "inspector: ${UltraHdrInspector.inspect(bytes)}")
        val decoded = assertNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        assertEquals(w, decoded.width)
        assertEquals(h, decoded.height)
        val gainmap = assertNotNull(decoded.gainmap, "decoded bitmap has a gain map")
        assertTrue(abs(gainmap.ratioMax[0] - 4f) < 1e-3f, "ratioMax ${gainmap.ratioMax.toList()}")
        assertTrue(abs(gainmap.displayRatioForFullHdr - 4f) < 1e-3f, "displayRatioForFullHdr ${gainmap.displayRatioForFullHdr}")
        assertTrue(abs(gainmap.minDisplayRatioForHdrTransition - 1f) < 1e-3f,
            "minDisplayRatioForHdrTransition ${gainmap.minDisplayRatioForHdrTransition}")
        assertEquals(gw, gainmap.gainmapContents.width)
        assertEquals(gh, gainmap.gainmapContents.height)
    }
}

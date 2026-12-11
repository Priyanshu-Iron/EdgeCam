package com.edgecam.processing

import android.graphics.Bitmap
import android.graphics.Gainmap
import android.os.Build
import com.edgecam.pipelinejni.GainMapInfo
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

data class EncodedImage(val bytes: ByteArray)

interface UltraHdrWriter {
    /** rgba: width*height*4; gain: gainWidth*gainHeight (null = SDR only). JPEG quality 95. */
    fun encode(rgba: ByteBuffer, width: Int, height: Int, gain: ByteBuffer?, gainInfo: GainMapInfo?): EncodedImage
}

/**
 * Spec D14 and 6.7: the platform encoder writes the Ultra HDR container (Bitmap + Gainmap + compress). The gain map
 * values come from the pipeline result (ratioMin, ratioMax, gamma, epsilons); minDisplayRatioForHdrTransition is 1 and
 * displayRatioForFullHdr is ratioMax, not the platform defaults. Below API 34 there is no Gainmap: SDR JPEG only.
 */
class PlatformUltraHdrWriter : UltraHdrWriter {
    override fun encode(rgba: ByteBuffer, width: Int, height: Int, gain: ByteBuffer?, gainInfo: GainMapInfo?): EncodedImage {
        require(rgba.capacity() >= width * height * 4) { "rgba buffer holds ${rgba.capacity()} bytes, need ${width * height * 4}" }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        var gainBitmap: Bitmap? = null
        try {
            rgba.rewind()
            bitmap.copyPixelsFromBuffer(rgba)   // bytes R, G, B, A
            if (gain != null && gainInfo != null && Build.VERSION.SDK_INT >= 34) {
                gainBitmap = gainBitmap(gain, gainInfo)
                bitmap.gainmap = gainmap(gainBitmap, gainInfo)
            }
            val out = ByteArrayOutputStream(width * height)
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) { "Bitmap.compress failed" }
            return EncodedImage(out.toByteArray())
        } finally {
            bitmap.recycle()
            gainBitmap?.recycle()
        }
    }

    /** ALPHA_8 bitmap filled row by row at its own rowBytes (it may pad rows); [gain] rows are unpadded. */
    private fun gainBitmap(gain: ByteBuffer, info: GainMapInfo): Bitmap {
        val w = info.width
        val h = info.height
        require(gain.capacity() >= w * h) { "gain map buffer holds ${gain.capacity()} bytes, need ${w * h}" }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
        val rowBytes = bmp.rowBytes
        val padded = ByteBuffer.allocate(rowBytes * h)
        val row = ByteArray(w)
        for (y in 0 until h) {
            gain.position(y * w)
            gain.get(row)
            padded.position(y * rowBytes)
            padded.put(row)
        }
        gain.rewind()
        padded.rewind()
        bmp.copyPixelsFromBuffer(padded)
        return bmp
    }

    private fun gainmap(contents: Bitmap, info: GainMapInfo): Gainmap {
        check(Build.VERSION.SDK_INT >= 34) { "Gainmap needs API 34" }
        val rMin = info.ratioMin.toFloat()
        val rMax = info.ratioMax.toFloat()
        val g = info.gamma.toFloat()
        val eSdr = info.epsilonSdr.toFloat()
        val eHdr = info.epsilonHdr.toFloat()
        return Gainmap(contents).apply {
            setRatioMin(rMin, rMin, rMin)
            setRatioMax(rMax, rMax, rMax)
            setGamma(g, g, g)
            setEpsilonSdr(eSdr, eSdr, eSdr)
            setEpsilonHdr(eHdr, eHdr, eHdr)
            minDisplayRatioForHdrTransition = 1f
            displayRatioForFullHdr = rMax
        }
    }
}

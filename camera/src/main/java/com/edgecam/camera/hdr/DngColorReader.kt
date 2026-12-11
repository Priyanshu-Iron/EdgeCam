package com.edgecam.camera.hdr

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.params.ColorSpaceTransform
import android.os.Build
import android.util.Rational
import com.edgecam.core.color.DngColor
import com.edgecam.core.color.DngColorInfo

/** The DNG colour tags the pipeline needs, read from CameraCharacteristics (what DngCreator would write). */
object DngColorReader {
    fun read(c: CameraCharacteristics, width: Int, height: Int): DngColorInfo = info(
        colorMatrix1 = rationals(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)),
        colorMatrix2 = rationals(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)),
        forwardMatrix1 = rationals(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)),
        forwardMatrix2 = rationals(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)),
        illuminant1 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1),
        illuminant2 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt(),
        width = width,
        height = height,
        manufacturer = Build.MANUFACTURER,
        model = Build.MODEL,
        brand = Build.BRAND,
    )

    /** Camera2 illuminant values are the EXIF LightSource values DNG uses; a missing one is 0 (unknown). */
    internal fun info(
        colorMatrix1: List<Pair<Int, Int>>?,
        colorMatrix2: List<Pair<Int, Int>>?,
        forwardMatrix1: List<Pair<Int, Int>>?,
        forwardMatrix2: List<Pair<Int, Int>>?,
        illuminant1: Int?,
        illuminant2: Int?,
        width: Int,
        height: Int,
        manufacturer: String,
        model: String,
        brand: String,
    ): DngColorInfo {
        val (origin, size) = DngColor.crop(width, height)
        return DngColorInfo(
            colorMatrix1 = colorMatrix1?.let(DngColor::matrix),
            colorMatrix2 = colorMatrix2?.let(DngColor::matrix),
            forwardMatrix1 = forwardMatrix1?.let(DngColor::matrix),
            forwardMatrix2 = forwardMatrix2?.let(DngColor::matrix),
            calibrationIlluminant1 = illuminant1 ?: 0,
            calibrationIlluminant2 = illuminant2 ?: 0,
            defaultCropOrigin = origin,
            defaultCropSize = size,
            make = manufacturer,
            model = model,
            uniqueCameraModel = DngColor.uniqueCameraModel(model, manufacturer, brand),
        )
    }

    private fun rationals(t: ColorSpaceTransform?): List<Pair<Int, Int>>? = t?.let { transform ->
        arrayOfNulls<Rational>(9).also { transform.copyElements(it, 0) }.map { it!!.numerator to it.denominator }
    }
}

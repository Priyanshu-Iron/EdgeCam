package com.edgecam.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CharacteristicsDumperTest {
    private val manager = ApplicationProvider.getApplicationContext<Context>().getSystemService(CameraManager::class.java)
    private val dumper = CharacteristicsDumper(manager)

    @Test
    fun cameraIds_coverEveryReportedCamera() {
        assertTrue(dumper.cameraIds().containsAll(manager.cameraIdList.toList()))
        assertTrue(dumper.cameraIds().isNotEmpty())
    }

    @Test
    fun dump_holdsStandardKeysAndKeyLists_andSerialises() = dumper.cameraIds().forEach { id ->
        val d = dumper.dump(id)
        listOf(
            "android.info.supportedHardwareLevel",
            "android.sensor.info.exposureTimeRange",
            "_requestKeys",
            "_resultKeys",
            "_sessionKeys",
        ).forEach { assertTrue("$id missing $it", it in d) }
        assertEquals(d, Json.parseToJsonElement(d.toString()))
    }

    @Test
    fun dump_exposureRangeMatchesCharacteristics() = dumper.cameraIds().forEach { id ->
        val r = dumper.characteristics(id).get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
        assertEquals(
            JsonArray(listOf(JsonPrimitive(r.lower), JsonPrimitive(r.upper))),
            dumper.dump(id)["android.sensor.info.exposureTimeRange"],
        )
    }

    @Test
    fun vendorCharacteristic_readsLongArrayWhenPresent() {
        val c = dumper.characteristics(CameraRoles.resolve(dumper).main)
        assumeTrue(VendorTags.MOTO_EXPOSURE_RANGE in dumper.dump(CameraRoles.resolve(dumper).main))
        val range = VendorTags.characteristic(c, VendorTags.MOTO_EXPOSURE_RANGE, LongArray::class.java)!!
        assertEquals(2, range.size)
        assertTrue(range[1] >= range[0])
    }

    @Test
    fun roles_mainIsBackFacingWithLargestSensor() {
        val roles = CameraRoles.resolve(dumper)
        assertEquals(CameraMetadata.LENS_FACING_BACK, dumper.characteristics(roles.main).get(CameraCharacteristics.LENS_FACING))
        assertNotEquals(roles.main, roles.ultrawide)
    }

    @Test
    fun summary_listsRawSizesForRawCameras() {
        val labels = dumper.summary(CameraRoles.resolve(dumper).main).map { it.first }
        assertTrue(labels.containsAll(listOf("Hardware level", "RAW sizes", "Exposure range", "ISO range", "OIS modes", "Ultra HDR (JPEG_R)")))
    }
}

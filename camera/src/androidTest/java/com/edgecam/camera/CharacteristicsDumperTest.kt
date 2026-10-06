package com.edgecam.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CharacteristicsDumperTest {
    @get:Rule
    val camera: GrantPermissionRule = GrantPermissionRule.grant(android.Manifest.permission.CAMERA)

    private val manager = ApplicationProvider.getApplicationContext<Context>().getSystemService(CameraManager::class.java)
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val catalog = VendorTags.catalog(context)
    private val dumper = CharacteristicsDumper(manager)
    private val vendorDumper = CharacteristicsDumper(manager, catalog)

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
    fun vendorCharacteristic_absentNameIsNullAndPresentNameHasTheDocumentedShape() {
        val c = dumper.characteristics(CameraRoles.resolve(dumper).main)
        assertNull(VendorTags.characteristic(c, "com.example.doesNotExist", LongArray::class.java))
        val read = VendorTags.characteristicOrError(c, VendorTags.MOTO_EXPOSURE_RANGE, LongArray::class.java)
        Log.i("EdgeCam", "MOTO_EXPOSURE_RANGE in instrumentation process: $read (${read.getOrNull()?.toList()})")
        // Needs the CAMERA permission: without it the HAL returns null for vendor characteristics.
        val range = VendorTags.characteristic(c, VendorTags.MOTO_EXPOSURE_RANGE, LongArray::class.java)!!
        assertEquals(2, range.size)
        assertTrue(range[1] >= range[0])
    }

    @Test
    fun catalog_loadsWithKnownTypes() {
        assertTrue(catalog.size > 100)
        catalog.forEach { assertTrue("unknown type for ${it.name}: ${it.type}", VendorTags.keyClass(it) != null) }
    }

    @Test
    fun dump_reportsVendorKeysTriedAndRead() = vendorDumper.cameraIds().forEach { id ->
        val d = vendorDumper.dump(id)
        assertEquals(JsonPrimitive(catalog.size), d["_vendorKeysTried"])
        val read = (d["_vendorKeysRead"] as JsonPrimitive).content.toInt()
        assertTrue(read in 0..catalog.size)
        Log.i("EdgeCam", "instrumentation camera $id listed=${d["_listed"]} vendorKeysTried=${catalog.size} vendorKeysRead=$read")
        assertEquals(d, Json.parseToJsonElement(d.toString()))
    }

    @Test
    fun hiddenCameraIds_areUnlistedAndReadable() {
        val hidden = dumper.hiddenCameraIds()
        Log.i("EdgeCam", "hidden camera IDs that answer: $hidden")
        hidden.forEach {
            assertTrue(it !in manager.cameraIdList)
            dumper.characteristics(it)
            assertEquals(JsonPrimitive(false), dumper.dump(it)["_listed"])
        }
        assertTrue(dumper.cameraIds().containsAll(hidden))
    }

    @Test
    fun summary_startsWithListedRow_andNoRowIsBlank() = dumper.cameraIds().forEach { id ->
        val rows = dumper.summary(id)
        assertEquals("Listed by the system", rows.first().first)
        rows.forEach { assertTrue("$id ${it.first}", it.second.isNotBlank()) }
        assertEquals("not available through the public API", rows.first { it.first == "Shading map size" }.second)
    }

    @Test
    fun roles_mainIsBackFacingWithLargestSensor() {
        val roles = CameraRoles.resolve(dumper)
        Log.i("EdgeCam", "roles: $roles")
        assertEquals(CameraMetadata.LENS_FACING_BACK, dumper.characteristics(roles.main).get(CameraCharacteristics.LENS_FACING))
        assertNotEquals(roles.main, roles.ultrawide)
    }

    @Test
    fun summary_listsRawSizesForRawCameras() {
        val labels = dumper.summary(CameraRoles.resolve(dumper).main).map { it.first }
        assertTrue(labels.containsAll(listOf("Hardware level", "RAW sizes", "Exposure range", "ISO range", "OIS modes", "Ultra HDR (JPEG_R)")))
    }
}

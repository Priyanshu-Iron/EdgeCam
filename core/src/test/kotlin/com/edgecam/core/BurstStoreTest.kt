package com.edgecam.core

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BurstStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun requireSpace_refusesWithAmounts() {
        val root = tmp.newFolder()
        val e = assertFailsWith<InsufficientSpaceException> { BurstStore(root) { 100L }.requireSpace(10, 10) }
        assertEquals(110L, e.neededBytes)
        assertEquals(100L, e.availableBytes)
        BurstStore(root) { 110L }.requireSpace(10, 10)
    }

    @Test
    fun requireSpace_defaultMeasuresNearestExistingAncestorOfMissingRoot() {
        val root = tmp.newFolder().resolve("not").resolve("yet").resolve("bursts")
        BurstStore(root).requireSpace(1, 1)
    }

    @Test
    fun newBurstFolder_isUniqueWithinOneSecond() {
        val store = BurstStore(tmp.newFolder())
        val now = LocalDateTime.of(2026, 10, 6, 21, 14, 3)
        val a = store.newBurstFolder(now)
        val b = store.newBurstFolder(now)
        assertEquals("2026-10-06_21-14-03", a.name)
        assertEquals("2026-10-06_21-14-03_2", b.name)
        assertTrue(a.isDirectory && b.isDirectory)
    }

    @Test
    fun newBurstFolder_createsMissingRoot() {
        val root = tmp.newFolder().resolve("bursts")
        val folder = BurstStore(root).newBurstFolder(LocalDateTime.of(2026, 10, 6, 21, 14, 3))
        assertTrue(folder.isDirectory)
    }

    @Test(timeout = 5000)
    fun newBurstFolder_throwsWhenRootCannotBeCreated() {
        val notADirectory = tmp.newFile("bursts")
        assertFailsWith<IOException> { BurstStore(notADirectory).newBurstFolder(LocalDateTime.of(2026, 10, 6, 21, 14, 3)) }
    }

    @Test
    fun frameFile_padsIndexToAtLeastTwoDigits() {
        val store = BurstStore(tmp.newFolder())
        val folder = tmp.newFolder()
        assertEquals("frame_00.dng", store.frameFile(folder, 0).name)
        assertEquals("frame_100.dng", store.frameFile(folder, 100).name)
    }

    @Test
    fun writeShading_isLittleEndianFloat32() {
        val store = BurstStore(tmp.newFolder())
        val folder = tmp.newFolder()
        val name = store.writeShading(folder, 3, floatArrayOf(1f, 2.5f))
        assertEquals("shading_03.bin", name)
        val bytes = folder.resolve(name).readBytes()
        assertEquals(8, bytes.size)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1f, buf.getFloat())
        assertEquals(2.5f, buf.getFloat())
    }

    @Test
    fun writeManifest_writesBurstJsonAndLeavesNoTempFile() {
        val store = BurstStore(tmp.newFolder())
        val folder = tmp.newFolder()
        val m = BurstManifest(
            appVersion = "0.1", model = "m", buildFingerprint = "fp", cameraId = "0", captureFormat = "RAW16",
            width = 4, height = 2, cfa = "RGGB", requested = RequestedSettings(1, false),
            frames = emptyList(), gyro = emptyList(), temperatures = emptyList(),
        )
        store.writeManifest(folder, m)
        assertEquals(m, BurstManifestJson.decode(folder.resolve("burst.json").readText()))
        assertEquals(listOf("burst.json"), folder.list()!!.toList())
    }
}

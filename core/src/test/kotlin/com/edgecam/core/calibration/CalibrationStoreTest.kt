package com.edgecam.core.calibration

import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CalibrationStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var storeRoot: File
    private lateinit var incoming: File
    private lateinit var store: CalibrationStore
    private val fixture = File(System.getProperty("edgecam.testdata"), "calibration_v1/0")

    @Before
    fun setUp() {
        storeRoot = tmp.newFolder("store")
        incoming = tmp.newFolder("incoming")
        store = CalibrationStore(storeRoot, incoming)
    }

    private fun install(into: File, id: String = "0"): File = File(into, id).also { fixture.copyRecursively(it) }
    private fun json(dir: File) = File(dir, "calibration.json")
    private fun edit(dir: File, f: (String) -> String) = json(dir).let { it.writeText(f(it.readText())) }

    private fun invalid(dir: File): List<String> =
        assertIs<CalibrationLoad.Invalid>(store.validate(dir)).problems

    @Test
    fun fixtureLoads() {
        install(storeRoot)
        val cal = assertIs<CalibrationLoad.Loaded>(store.load("0")).calibration
        assertEquals(1.8, cal.noise.isos[1].a[2])
        assertEquals(3, cal.hotPixels.count)
        assertEquals(false, cal.shading.rawShadingApplied)
        assertEquals(listOf(1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0), cal.noise.isos[0].noiseShape)
    }

    @Test
    fun absentNullableKeysReadAsNull() {
        val dir = install(storeRoot)
        edit(dir) { it.replace("\"reason\": null,", "").replace("\"halRatio\": 0.07", "\"x\": 0") }
        val cal = assertIs<CalibrationLoad.Loaded>(store.load("0")).calibration
        assertEquals(null, cal.hotPixels.reason)
        assertEquals(null, cal.noise.isos[0].halRatio)
    }

    @Test
    fun schema2IsUnsupported() {
        val dir = install(storeRoot)
        edit(dir) { it.replace("\"schemaVersion\": 1", "\"schemaVersion\": 2").replace("\"noise\"", "\"noiseX\"") }
        assertEquals(CalibrationLoad.UnsupportedSchema(2), store.load("0"))
    }

    private fun externalStore(name: String): File {
        val path = System.getenv(name)
        assumeTrue("$name not set", !path.isNullOrEmpty())
        val dir = File(path!!)
        assumeTrue("$name does not exist: $path", File(dir, "calibration.json").isFile)
        return dir
    }

    // Cross-reader check (tools/tests/test_cross_readers.py): the Python-written schema 2 copy.
    @Test
    fun externalSchema2StoreIsUnsupported() {
        val dir = externalStore("EDGECAM_SCHEMA2_STORE")
        assertEquals(CalibrationLoad.UnsupportedSchema(2), store.validate(dir))
    }

    // Cross-reader check: the provisional store built by calibrate.py (or a copy with halRatio removed).
    @Test
    fun externalProvisionalStoreLoads() {
        val dir = externalStore("EDGECAM_STORE")
        assertIs<CalibrationLoad.Loaded>(store.validate(dir))
    }

    @Test
    fun missingFolderIsMissing() {
        assertEquals(CalibrationLoad.Missing, store.load("0"))
    }

    @Test
    fun corruptionsAreInvalid() {
        val a = install(tmp.newFolder("a"))
        File(a, "hotpixels.bin").let { it.writeBytes(it.readBytes().copyOf(20)) }
        assertTrue(invalid(a).any { "hotpixels.bin" in it })

        val b = install(tmp.newFolder("b"))
        File(b, "shading_gain.bin").let { f -> f.writeBytes(f.readBytes().also { it[0] = 'X'.code.toByte() }) }
        assertTrue(invalid(b).any { "shading_gain.bin" in it })

        val c = install(tmp.newFolder("c"))
        edit(c) { it.replace("0.1,\n          0.11,\n          0.12,\n          0.13", "0.1,\n          0.11,\n          0.12") }
        assertTrue(invalid(c).any { "noise.isos[0].a" in it })

        val d = install(tmp.newFolder("d"))
        File(d, "hotpixels.bin").let { f ->
            val bytes = f.readBytes()
            val out = bytes.copyOf()
            // swap first and last 12 byte records
            for (i in 0 until 12) { out[12 + i] = bytes[12 + 24 + i]; out[12 + 24 + i] = bytes[12 + i] }
            f.writeBytes(out)
        }
        assertTrue(invalid(d).any { "hotpixels.bin" in it && "sorted" in it })
    }

    @Test
    fun importReplacesOnlyWhenValid() {
        install(storeRoot)
        val inc = install(incoming)
        edit(inc) { it.replace("2026-12-11T00:00:00Z", "2027-01-01T00:00:00Z") }
        val r = store.importIncoming()
        assertIs<CalibrationLoad.Loaded>(r["0"])
        assertEquals("2027-01-01T00:00:00Z", assertIs<CalibrationLoad.Loaded>(store.load("0")).calibration.createdAt)
        assertTrue(!File(incoming, "0").exists())

        val bad = install(incoming)
        File(bad, "hotpixels.bin").let { it.writeBytes(it.readBytes().copyOf(20)) }
        val r2 = store.importIncoming()
        assertIs<CalibrationLoad.Invalid>(r2["0"])
        assertEquals("2027-01-01T00:00:00Z", assertIs<CalibrationLoad.Loaded>(store.load("0")).calibration.createdAt)
        assertTrue(File(incoming, "0").exists())
    }

    @Test
    fun importRefusesCameraIdMismatch() {
        install(incoming, "2")
        val r = store.importIncoming()
        val inv = assertIs<CalibrationLoad.Invalid>(r["2"])
        assertTrue(inv.problems.any { "cameraId 0 does not match folder 2" in it })
        assertTrue(File(incoming, "2").exists())
    }

    @Test
    fun summaryRows() {
        install(storeRoot)
        val rows = CalibrationStore.summary("0", store.load("0"))
        assertTrue("ISOs" to "100, 1600" in rows)
        assertTrue("Lens shading" to "RAW not shaded: gain map applied" in rows)
    }

    // ---- I2: a null rawShadingApplied is inconclusive, never a definite answer

    @Test
    fun summaryNullShadingDecisionIsInconclusive() {
        val dir = install(storeRoot)
        edit(dir) { it.replace("\"rawShadingApplied\": false", "\"rawShadingApplied\": null") }
        val rows = CalibrationStore.summary("0", store.load("0")).toMap()
        val shading = rows.getValue("Lens shading")
        assertTrue(shading.startsWith("inconclusive"), shading)
        assertTrue("not applied" in shading, shading)
        assertTrue("already shaded" !in shading && "gain map applied" !in shading, shading)
    }

    @Test
    fun summaryRawAlreadyShaded() {
        val dir = install(storeRoot)
        edit(dir) { it.replace("\"rawShadingApplied\": false", "\"rawShadingApplied\": true") }
        val shading = CalibrationStore.summary("0", store.load("0")).toMap().getValue("Lens shading")
        assertTrue(shading.startsWith("RAW already shaded"), shading)
    }

    // ---- I4: replacing the store renames the old one aside and restores it when the swap fails

    private fun failingRename(failOn: (File, File) -> Boolean): (File, File) -> Boolean =
        { from, to -> if (failOn(from, to)) false else from.renameTo(to) }

    @Test
    fun importRollsBackWhenTheSwapFails() {
        install(storeRoot)
        val inc = install(incoming)
        edit(inc) { it.replace("2026-12-11T00:00:00Z", "2027-01-01T00:00:00Z") }
        val s = CalibrationStore(storeRoot, incoming, rename = failingRename { from, _ -> from.name == ".0.new" })
        val r = assertIs<CalibrationLoad.Invalid>(s.importIncoming()["0"])
        assertTrue(r.storeUnchanged)
        assertEquals("2026-12-11T00:00:00Z", assertIs<CalibrationLoad.Loaded>(s.load("0")).calibration.createdAt)
        assertTrue(File(incoming, "0").exists())
        assertTrue(storeRoot.listFiles()!!.map { it.name }.none { it.startsWith(".") }, storeRoot.listFiles()!!.joinToString())
        val rows = CalibrationStore.summary("0", r, incoming = true)
        assertTrue("Calibration" to "Nothing was imported; the stored calibration is unchanged." in rows, rows.toString())
    }

    @Test
    fun importLeavesStoreWhenBackupRenameFails() {
        install(storeRoot)
        install(incoming)
        val s = CalibrationStore(storeRoot, incoming, rename = failingRename { from, _ -> from.name == "0" })
        val r = assertIs<CalibrationLoad.Invalid>(s.importIncoming()["0"])
        assertTrue(r.storeUnchanged)
        assertIs<CalibrationLoad.Loaded>(s.load("0"))
    }

    @Test
    fun importWithoutPreviousStoreSaysNothingWasKept() {
        install(incoming)
        val s = CalibrationStore(storeRoot, incoming, rename = failingRename { from, _ -> from.name == ".0.new" })
        val r = assertIs<CalibrationLoad.Invalid>(s.importIncoming()["0"])
        assertEquals(CalibrationLoad.Missing, s.load("0"))
        val rows = CalibrationStore.summary("0", r, incoming = true)
        assertTrue(rows.none { "previous calibration was kept" in it.second }, rows.toString())
    }

    @Test
    fun storedInvalidDoesNotClaimAnImport() {
        val dir = install(storeRoot)
        File(dir, "hotpixels.bin").let { it.writeBytes(it.readBytes().copyOf(20)) }
        val rows = CalibrationStore.summary("0", store.load("0"))
        assertTrue(rows.none { "kept" in it.second || "imported" in it.second }, rows.toString())
    }

    // ---- M1: the file key must be a bare file name

    @Test
    fun fileKeyMustBeABareName() {
        for (bad in listOf("../hotpixels.bin", "/tmp/hotpixels.bin", "sub/hotpixels.bin", "sub\\\\hotpixels.bin", ".", "..")) {
            val dir = install(tmp.newFolder())
            edit(dir) { it.replace("\"file\": \"hotpixels.bin\"", "\"file\": \"$bad\"") }
            assertTrue(invalid(dir).any { "hotPixels.file" in it && "bare file name" in it }, "$bad: ${invalid(dir)}")
        }
        val sh = install(tmp.newFolder())
        File(sh.parentFile, "shading_gain.bin").writeBytes(File(sh, "shading_gain.bin").readBytes())
        edit(sh) { it.replace("\"file\": \"shading_gain.bin\"", "\"file\": \"../shading_gain.bin\"") }
        assertTrue(invalid(sh).any { "shading.file" in it && "bare file name" in it }, invalid(sh).toString())
    }

    // Cross-reader check: Python-written copies whose file key is not a bare name.
    @Test
    fun externalBadFileStoreIsInvalid() {
        val dir = externalStore("EDGECAM_BAD_FILE_STORE")
        val probs = assertIs<CalibrationLoad.Invalid>(store.validate(dir)).problems
        assertTrue(probs.any { ".file" in it && "bare file name" in it }, probs.toString())
    }
}

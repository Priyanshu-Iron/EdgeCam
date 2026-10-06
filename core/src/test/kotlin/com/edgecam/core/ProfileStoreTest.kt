package com.edgecam.core

import kotlinx.serialization.json.JsonObject
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ProfileStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun profile() = DeviceProfile(
        generatedAt = "t", appVersion = "0.1", model = "m", buildFingerprint = "fp", apiLevel = 37,
        cameras = mapOf("0" to CameraProfile(JsonObject(emptyMap()))),
    )

    private fun overridesJson() = """{"buildFingerprint":"fp","cameras":{"0":{"ois":{"verdict":"works"}}}}"""

    @Test
    fun saveTest_persistsImmediately_andSurvivesReload() {
        val dir = tmp.newFolder()
        val store = ProfileStore(dir)
        val r = TestResult(Verdict.WORKS, reason = "ok")
        store.save(profile())
        store.saveTest("0", "burstRate", r)
        assertEquals(r, ProfileStore(dir).load()!!.cameras["0"]!!.tests["burstRate"])
        assertEquals(setOf("burstRate"), store.savedTests("0"))
    }

    @Test
    fun saveTest_withoutProfile_throws() {
        val store = ProfileStore(tmp.newFolder())
        assertFailsWith<IllegalStateException> { store.saveTest("0", "burstRate", TestResult(Verdict.WORKS)) }
    }

    @Test
    fun saveTest_unknownCamera_throws() {
        val store = ProfileStore(tmp.newFolder())
        store.save(profile())
        assertFailsWith<IllegalStateException> { store.saveTest("9", "burstRate", TestResult(Verdict.WORKS)) }
    }

    @Test
    fun load_withoutFile_returnsNull() {
        assertNull(ProfileStore(tmp.newFolder()).load())
    }

    @Test
    fun savedTests_withoutProfileOrUnknownCamera_isEmpty() {
        val store = ProfileStore(tmp.newFolder())
        assertEquals(emptySet(), store.savedTests("0"))
        store.save(profile())
        assertEquals(emptySet(), store.savedTests("9"))
    }

    @Test
    fun load_mergesOverridesFile() {
        val dir = tmp.newFolder()
        val store = ProfileStore(dir)
        store.save(profile())
        File(dir, "profile_overrides.json").writeText(overridesJson())
        val loaded = store.load()!!.cameras["0"]!!.tests["ois"]!!
        assertEquals(Verdict.WORKS, loaded.verdict)
        assertEquals(VerdictSource.PC, loaded.source)
        assertEquals(emptySet(), store.savedTests("0"))
    }

    @Test
    fun load_withUnparseableOverrides_returnsUnmergedProfile() {
        val dir = tmp.newFolder()
        val store = ProfileStore(dir)
        store.save(profile())
        File(dir, "profile_overrides.json").writeText("not json {")
        assertEquals(profile(), store.load())
    }

    @Test
    fun concurrentSaveTest_losesNothing() {
        val store = ProfileStore(tmp.newFolder())
        store.save(profile())
        val threads = (0 until 8).map { i -> Thread { store.saveTest("0", "t$i", TestResult(Verdict.WORKS)) } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals((0 until 8).map { "t$it" }.toSet(), store.savedTests("0"))
    }
}

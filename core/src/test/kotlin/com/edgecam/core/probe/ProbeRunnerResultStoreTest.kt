package com.edgecam.core.probe

import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ProbeRunnerResultStoreTest {
    private class FakeStore(val saved: MutableMap<String, TestResult> = mutableMapOf()) : ResultStore {
        override fun requireCamera(cameraId: String) {}
        override fun saveTest(cameraId: String, name: String, result: TestResult) { saved[name] = result }
        override fun savedTests(cameraId: String): Set<String> = saved.keys.toSet()
    }

    private fun test(name: String, ran: MutableList<String>) = object : ProbeTest {
        override val name = name
        override val timeoutMs = 1000L
        override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
            ran += name
            return TestResult(Verdict.WORKS)
        }
    }

    @Test
    fun runnerWritesToAnyResultStore() = runTest {
        val store = FakeStore()
        val ran = mutableListOf<String>()
        ProbeRunner(listOf(test("a", ran)), store, MutableStateFlow(false)).runAll("0", resume = false)
        assertEquals(setOf("a"), store.saved.keys)

        val store2 = FakeStore(mutableMapOf("a" to TestResult(Verdict.WORKS)))
        ran.clear()
        ProbeRunner(listOf(test("a", ran), test("b", ran)), store2, MutableStateFlow(false)).runAll("0", resume = true)
        assertEquals(listOf("b"), ran)
    }
}

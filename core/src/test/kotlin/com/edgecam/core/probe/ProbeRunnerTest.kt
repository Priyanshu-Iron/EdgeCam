package com.edgecam.core.probe

import com.edgecam.core.CameraProfile
import com.edgecam.core.DeviceProfile
import com.edgecam.core.ProfileStore
import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class ProbeRunnerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val thermal = MutableStateFlow(false)

    private fun newStore(): ProfileStore {
        val store = ProfileStore(tmp.newFolder())
        store.save(
            DeviceProfile(
                generatedAt = "t", appVersion = "0.1", model = "m", buildFingerprint = "fp", apiLevel = 37,
                cameras = mapOf("0" to CameraProfile(JsonObject(emptyMap()))),
            ),
        )
        return store
    }

    private fun fake(
        name: String,
        timeoutMs: Long = 1000,
        body: suspend (awaitSetup: suspend (String) -> Unit) -> TestResult,
    ): ProbeTest = object : ProbeTest {
        override val name = name
        override val timeoutMs = timeoutMs
        override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit) = body(awaitSetup)
    }

    private fun TestScope.runner(store: ProfileStore, vararg tests: ProbeTest) =
        ProbeRunner(tests.toList(), store, thermal) { testScheduler.currentTime }

    private fun works(reason: String? = null) = TestResult(Verdict.WORKS, reason = reason)

    @Test
    fun savesEachResultAsSoonAsItFinishes() {
        runTest {
            val store = newStore()
            val r = runner(store, fake("first") { works() }, fake("second") { awaitCancellation() })
            val job = launch { r.runAll("0", resume = false) }
            runCurrent()
            assertEquals(setOf("first"), store.savedTests("0"))
            job.cancel()
        }
    }

    @Test
    fun timeout_isInconclusive_andNextTestRuns() {
        runTest {
            val store = newStore()
            val r = runner(store, fake("slow") { delay(5000); works() }, fake("next") { works("ok") })
            r.runAll("0", resume = false)
            val tests = store.load()!!.cameras["0"]!!.tests
            assertEquals(Verdict.INCONCLUSIVE, tests["slow"]!!.verdict)
            assertEquals("timeout", tests["slow"]!!.reason)
            assertEquals(JsonObject(mapOf("timeoutMs" to JsonPrimitive(1000L))), tests["slow"]!!.evidence)
            assertEquals(works("ok"), tests["next"])
        }
    }

    @Test
    fun perCameraTimeout_isAskedOfTheTestWithTheCameraId() {
        runTest {
            val store = newStore()
            val asked = mutableListOf<String>()
            val planned = object : ProbeTest {
                override val name = "planned"
                override val timeoutMs = 1000L
                override fun timeoutMs(cameraId: String): Long {
                    asked += cameraId
                    return 3000L
                }
                override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
                    delay(2000)
                    return works("long")
                }
            }
            val slow = object : ProbeTest {
                override val name = "slow"
                override val timeoutMs = 1000L
                override fun timeoutMs(cameraId: String) = 1500L
                override suspend fun run(cameraId: String, awaitSetup: suspend (String) -> Unit): TestResult {
                    delay(5000)
                    return works()
                }
            }
            runner(store, planned, slow).runAll("0", resume = false)
            val tests = store.load()!!.cameras["0"]!!.tests
            assertEquals(listOf("0"), asked)
            assertEquals(works("long"), tests["planned"])
            assertEquals("timeout", tests["slow"]!!.reason)
            assertEquals(JsonObject(mapOf("timeoutMs" to JsonPrimitive(1500L))), tests["slow"]!!.evidence)
        }
    }

    @Test
    fun probeFailure_isDoesNotWorkWithCode() {
        runTest {
            val store = newStore()
            runner(store, fake("t") { throw ProbeFailure(4, "camera device error") }).runAll("0", false)
            val t = store.load()!!.cameras["0"]!!.tests["t"]!!
            assertEquals(Verdict.DOES_NOT_WORK, t.verdict)
            assertEquals(JsonPrimitive(4), t.evidence["errorCode"])
            assertEquals("camera device error", t.reason)
        }
    }

    @Test
    fun probeFailure_withNullCode_hasJsonNullErrorCode() {
        runTest {
            val store = newStore()
            runner(store, fake("t") { throw ProbeFailure(null, "no code") }).runAll("0", false)
            val t = store.load()!!.cameras["0"]!!.tests["t"]!!
            assertEquals(Verdict.DOES_NOT_WORK, t.verdict)
            assertEquals(JsonNull, t.evidence["errorCode"])
        }
    }

    @Test
    fun unexpectedException_isInconclusive_notACrash() {
        runTest {
            val store = newStore()
            runner(store, fake("t") { throw IllegalStateException("boom") }).runAll("0", false)
            val t = store.load()!!.cameras["0"]!!.tests["t"]!!
            assertEquals(Verdict.INCONCLUSIVE, t.verdict)
            assertEquals("IllegalStateException: boom", t.reason)
        }
    }

    @Test
    fun error_propagates_andNothingIsSaved() {
        runTest {
            val store = newStore()
            val r = runner(store, fake("t") { throw OutOfMemoryError("oom") })
            assertFailsWith<OutOfMemoryError> { r.runAll("0", false) }
            assertEquals(emptySet(), store.savedTests("0"))
        }
    }

    @Test
    fun resume_skipsSavedTests() {
        runTest {
            val store = newStore()
            store.saveTest("0", "first", works())
            val invoked = mutableListOf<String>()
            fun tests() = arrayOf(
                fake("first") { invoked += "first"; works() },
                fake("second") { invoked += "second"; works() },
            )
            runner(store, *tests()).runAll("0", resume = true)
            assertEquals(listOf("second"), invoked)
            invoked.clear()
            runner(store, *tests()).runAll("0", resume = false)
            assertEquals(listOf("first", "second"), invoked)
        }
    }

    @Test
    fun resume_runningIndexAndTotalReferToFullList() {
        runTest {
            val store = newStore()
            store.saveTest("0", "a", works())
            val r = runner(store, fake("a") { works() }, fake("b") { awaitCancellation() })
            val job = launch { r.runAll("0", resume = true) }
            runCurrent()
            assertEquals(ProbeState.Running("b", 2, 2), r.state.value)
            job.cancel()
        }
    }

    @Test
    fun cancellation_writesNoVerdictForTheInterruptedTest_andStateIsIdle() {
        runTest {
            val store = newStore()
            val r = runner(store, fake("first") { works() }, fake("second") { awaitCancellation() })
            val job = launch { r.runAll("0", resume = false) }
            runCurrent()
            assertEquals(ProbeState.Running("second", 2, 2), r.state.value)
            job.cancel()
            runCurrent()
            assertEquals(setOf("first"), store.savedTests("0"))
            assertEquals(ProbeState.Idle, r.state.value)
        }
    }

    @Test
    fun awaitSetup_suspendsUntilConfirmed_andIsNotTimed() {
        runTest {
            val store = newStore()
            val r = runner(store, fake("t") { await -> await("Cover the lens"); works("own") })
            val job = launch { r.runAll("0", resume = false) }
            runCurrent()
            assertEquals(ProbeState.AwaitingSetup("t", "Cover the lens"), r.state.value)
            advanceTimeBy(10_000)
            assertEquals(ProbeState.AwaitingSetup("t", "Cover the lens"), r.state.value)
            r.confirmSetup()
            job.join()
            assertEquals(works("own"), store.load()!!.cameras["0"]!!.tests["t"])
        }
    }

    @Test
    fun awaitSetup_confirmReturnsStateToRunning() {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val r = runner(newStore(), fake("t") { await -> await("x"); gate.await(); works() })
            val job = launch { r.runAll("0", resume = false) }
            runCurrent()
            r.confirmSetup()
            runCurrent()
            assertEquals(ProbeState.Running("t", 1, 1), r.state.value)
            gate.complete(Unit)
            job.join()
        }
    }

    @Test
    fun severalAwaitSetups_runningTimeBetweenThemAccumulatesTowardTimeout() {
        runTest {
            val store = newStore()
            val r = runner(
                store,
                fake("t", timeoutMs = 1000) { await ->
                    delay(600); await("one")
                    delay(600); await("two")
                    works()
                },
            )
            val job = launch { r.runAll("0", resume = false) }
            advanceTimeBy(700)
            assertEquals(ProbeState.AwaitingSetup("t", "one"), r.state.value)
            advanceTimeBy(5000)
            r.confirmSetup()
            job.join()
            // 600 ms before the wait plus 400 ms of the second delay exhaust the 1000 ms budget.
            val t = store.load()!!.cameras["0"]!!.tests["t"]!!
            assertEquals("timeout", t.reason)
        }
    }

    @Test
    fun severalAwaitSetups_withinBudgetDoNotTimeOut() {
        runTest {
            val store = newStore()
            val r = runner(
                store,
                fake("t", timeoutMs = 1000) { await ->
                    delay(400); await("one")
                    delay(400); await("two")
                    delay(100)
                    works("done")
                },
            )
            val job = launch { r.runAll("0", resume = false) }
            advanceTimeBy(500)
            advanceTimeBy(3000)
            r.confirmSetup()
            advanceTimeBy(500)
            advanceTimeBy(3000)
            r.confirmSetup()
            job.join()
            assertEquals(works("done"), store.load()!!.cameras["0"]!!.tests["t"])
        }
    }

    @Test
    fun timeout_waitsForCancelledTestFinally_beforeNextTestStarts() {
        runTest {
            val events = mutableListOf<String>()
            val store = newStore()
            val r = runner(
                store,
                fake("slow") {
                    try {
                        delay(5000)
                        works()
                    } finally {
                        events += "slow-finally-start"
                        withContext(NonCancellable) { delay(50) }
                        events += "slow-finally-end"
                    }
                },
                fake("next") { events += "next-start"; works() },
            )
            r.runAll("0", resume = false)
            assertEquals(listOf("slow-finally-start", "slow-finally-end", "next-start"), events)
            assertEquals("timeout", store.load()!!.cameras["0"]!!.tests["slow"]!!.reason)
        }
    }

    @Test
    fun confirmSetup_whenNothingAwaiting_isNoOp() {
        runTest {
            val r = runner(newStore(), fake("t") { works() })
            r.confirmSetup()
            assertEquals(ProbeState.Idle, r.state.value)
            r.runAll("0", false)
            r.confirmSetup()
            assertEquals(ProbeState.Done("0"), r.state.value)
        }
    }

    @Test
    fun thermalSevere_pausesBetweenTests() {
        runTest {
            val invoked = mutableListOf<String>()
            val r = runner(
                newStore(),
                fake("first") { invoked += "first"; thermal.value = true; works() },
                fake("second") { invoked += "second"; works() },
            )
            val job = launch { r.runAll("0", resume = false) }
            runCurrent()
            assertEquals(ProbeState.PausedThermal, r.state.value)
            assertEquals(listOf("first"), invoked)
            thermal.value = false
            job.join()
            assertEquals(listOf("first", "second"), invoked)
            assertEquals(ProbeState.Done("0"), r.state.value)
        }
    }

    @Test
    fun finishesInDoneState() {
        runTest {
            val r = runner(newStore(), fake("t") { works() })
            r.runAll("0", false)
            assertEquals(ProbeState.Done("0"), r.state.value)
        }
    }

    @Test
    fun runAll_whileAnotherRunIsInProgress_throws() {
        runTest {
            val r = runner(newStore(), fake("t") { awaitCancellation() })
            val job = launch { r.runAll("0", false) }
            runCurrent()
            assertFailsWith<IllegalStateException> { r.runAll("0", false) }
            job.cancel()
            runCurrent()
            assertEquals(ProbeState.Idle, r.state.value)
        }
    }

    @Test
    fun runAll_withoutProfile_throws() {
        runTest {
            val r = runner(ProfileStore(tmp.newFolder()), fake("t") { works() })
            assertFailsWith<IllegalStateException> { r.runAll("0", false) }
        }
    }

    @Test
    fun runAll_unknownCamera_throwsBeforeRunningAnyTest() {
        runTest {
            var invoked = false
            val r = runner(newStore(), fake("t") { invoked = true; works() })
            assertFailsWith<IllegalStateException> { r.runAll("9", false) }
            assertEquals(false, invoked)
            assertEquals(ProbeState.Idle, r.state.value)
        }
    }

    @Test
    fun abandonedSetupWait_testReturnsResult_isSavedAndNextTestRuns() {
        runTest(timeout = 5.seconds) {
            val store = newStore()
            val r = runner(
                store,
                fake("a") { await ->
                    try { withTimeout(30_000) { await("Cover the lens") } } catch (e: TimeoutCancellationException) { }
                    works("late")
                },
                fake("b") { works("next") },
            )
            r.runAll("0", resume = false)
            val tests = store.load()!!.cameras["0"]!!.tests
            assertEquals(works("late"), tests["a"])
            assertEquals(works("next"), tests["b"])
            assertEquals(ProbeState.Done("0"), r.state.value)
        }
    }

    @Test
    fun abandonedSetupWait_thenSecondAwaitSetup_isConfirmedAndCompletes() {
        runTest(timeout = 5.seconds) {
            val store = newStore()
            val r = runner(
                store,
                fake("a") { await ->
                    try { withTimeout(30_000) { await("one") } } catch (e: TimeoutCancellationException) { }
                    await("two")
                    works("own")
                },
            )
            val job = launch { r.runAll("0", resume = false) }
            advanceTimeBy(31_000)
            assertEquals(ProbeState.AwaitingSetup("a", "two"), r.state.value)
            r.confirmSetup()
            job.join()
            assertEquals(works("own"), store.load()!!.cameras["0"]!!.tests["a"])
        }
    }

    @Test
    fun confirmAfterAbandonedSetupWait_doesNotConfirmTheNextSetupWait() {
        runTest(timeout = 5.seconds) {
            val r = runner(
                newStore(),
                fake("a", timeoutMs = 100_000) { await ->
                    try { withTimeout(30_000) { await("one") } } catch (e: TimeoutCancellationException) { }
                    delay(1000)
                    await("two")
                    works()
                },
            )
            val job = launch { r.runAll("0", resume = false) }
            advanceTimeBy(30_500)
            assertEquals(ProbeState.Running("a", 1, 1), r.state.value)
            r.confirmSetup() // nothing is awaiting: must not pre-confirm the next wait
            advanceTimeBy(1000)
            assertEquals(ProbeState.AwaitingSetup("a", "two"), r.state.value)
            r.confirmSetup()
            job.join()
        }
    }

    @Test
    fun testThrowingOwnTimeoutCancellation_isInconclusive_andNextTestRuns() {
        runTest(timeout = 5.seconds) {
            val store = newStore()
            val r = runner(
                store,
                fake("a", timeoutMs = 100_000) { withTimeout(10) { awaitCancellation() } },
                fake("b") { works("next") },
            )
            r.runAll("0", resume = false)
            val tests = store.load()!!.cameras["0"]!!.tests
            assertEquals(Verdict.INCONCLUSIVE, tests["a"]!!.verdict)
            assertTrue(tests["a"]!!.reason!!.contains("TimeoutCancellationException"))
            assertEquals(works("next"), tests["b"])
        }
    }
}

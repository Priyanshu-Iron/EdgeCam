package com.edgecam.core.probe

import com.edgecam.core.ProfileStore
import com.edgecam.core.TestResult
import com.edgecam.core.Verdict
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

open class ProbeFailure(val code: Int?, message: String) : Exception(message)

interface ProbeTest {
    val name: String
    val timeoutMs: Long

    /**
     * The budget for a run on [cameraId], asked once when the run starts. Defaults to [timeoutMs]; a test whose
     * duration depends on earlier results (e.g. the exposure the long exposure test found) computes it here.
     */
    fun timeoutMs(cameraId: String): Long = timeoutMs

    /** awaitSetup shows an instruction and suspends until the user confirms. A test may call it several times. */
    suspend fun run(cameraId: String, awaitSetup: suspend (instruction: String) -> Unit): TestResult
}

sealed interface ProbeState {
    data object Idle : ProbeState
    data class AwaitingSetup(val test: String, val instruction: String) : ProbeState
    data class Running(val test: String, val index: Int, val total: Int) : ProbeState
    data object PausedThermal : ProbeState
    data class Done(val cameraId: String) : ProbeState
}

/**
 * Runs [tests] one at a time against one camera, saving each verdict as soon as it is known.
 *
 * Only time the test is actually running counts toward its `timeoutMs`; time spent in `awaitSetup` does not.
 * Thermal pauses happen between tests, so they never overlap a running test. `ProfileStore` I/O is blocking
 * and is called directly: the caller chooses the dispatcher.
 */
class ProbeRunner(
    private val tests: List<ProbeTest>,
    private val store: ProfileStore,
    private val thermalSevere: StateFlow<Boolean>,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val _state = MutableStateFlow<ProbeState>(ProbeState.Idle)
    val state: StateFlow<ProbeState> = _state

    private val active = AtomicBoolean(false)
    private val pendingSetup = AtomicReference<CompletableDeferred<Unit>?>(null)

    /** resume = true skips tests that already have a saved result for this camera. */
    suspend fun runAll(cameraId: String, resume: Boolean) {
        check(active.compareAndSet(false, true)) { "runAll is already in progress" }
        try {
            val profile = checkNotNull(store.load()) { "No device profile saved yet" }
            checkNotNull(profile.cameras[cameraId]) { "Unknown camera $cameraId" }
            val skip = if (resume) store.savedTests(cameraId) else emptySet()
            tests.forEachIndexed { i, test ->
                if (test.name in skip) return@forEachIndexed
                if (thermalSevere.value) {
                    _state.value = ProbeState.PausedThermal
                    thermalSevere.first { !it }
                }
                val running = ProbeState.Running(test.name, i + 1, tests.size)
                _state.value = running
                store.saveTest(cameraId, test.name, runTimed(test, cameraId, running))
            }
            _state.value = ProbeState.Done(cameraId)
        } catch (t: Throwable) {
            _state.value = ProbeState.Idle
            throw t
        } finally {
            pendingSetup.set(null)
            active.set(false)
        }
    }

    /** Releases the test currently suspended in `awaitSetup`; does nothing when none is waiting. */
    fun confirmSetup() {
        pendingSetup.getAndSet(null)?.complete(Unit)
    }

    /**
     * Runs the test in a child coroutine and waits for whichever comes first: the test finishing, the test
     * starting a setup wait, or the remaining budget elapsing. While a setup wait is open the clock is stopped;
     * elapsed running time is measured with [nowMs] and subtracted from the budget.
     */
    private suspend fun runTimed(test: ProbeTest, cameraId: String, running: ProbeState.Running): TestResult =
        coroutineScope {
            val setupStarted = Channel<Unit>(Channel.UNLIMITED)
            val setupEnded = Channel<Unit>(Channel.UNLIMITED)
            val awaitSetup: suspend (String) -> Unit = { instruction ->
                val confirmed = CompletableDeferred<Unit>()
                pendingSetup.set(confirmed)
                _state.value = ProbeState.AwaitingSetup(test.name, instruction)
                setupStarted.send(Unit)
                try {
                    confirmed.await()
                } finally {
                    // Also runs when the test abandons the wait, so the runner never blocks on a dead wait.
                    pendingSetup.compareAndSet(confirmed, null)
                    _state.value = running
                    setupEnded.trySend(Unit)
                }
            }
            val job: Deferred<TestResult> = async { execute(test, cameraId, awaitSetup) }

            val budgetMs = test.timeoutMs(cameraId)
            var remaining = budgetMs
            var result: TestResult? = null
            while (result == null) {
                val segmentStart = nowMs()
                val step = withTimeoutOrNull(remaining) {
                    select<Step> {
                        job.onAwait { Step.Finished(it) }
                        setupStarted.onReceive { Step.SetupStarted }
                    }
                }
                when (step) {
                    null -> {
                        job.cancelAndJoin()
                        result = TestResult(
                            Verdict.INCONCLUSIVE,
                            reason = "timeout",
                            evidence = JsonObject(mapOf("timeoutMs" to JsonPrimitive(budgetMs))),
                        )
                    }
                    is Step.Finished -> result = step.result
                    Step.SetupStarted -> {
                        remaining -= nowMs() - segmentStart
                        select<Unit> {
                            setupEnded.onReceive { }
                            job.onJoin { }
                        }
                        if (job.isCompleted) result = job.await()
                    }
                }
            }
            result
        }

    private sealed interface Step {
        data class Finished(val result: TestResult) : Step
        data object SetupStarted : Step
    }

    private suspend fun execute(
        test: ProbeTest,
        cameraId: String,
        awaitSetup: suspend (String) -> Unit,
    ): TestResult = try {
        test.run(cameraId, awaitSetup)
    } catch (e: CancellationException) {
        // Cancelled by the runner (timeout) or by the caller: propagate. Otherwise the test raised it itself.
        if (!currentCoroutineContext().isActive) throw e
        TestResult(Verdict.INCONCLUSIVE, reason = "${e::class.simpleName}: ${e.message}")
    } catch (e: ProbeFailure) {
        TestResult(
            Verdict.DOES_NOT_WORK,
            reason = e.message,
            evidence = JsonObject(mapOf("errorCode" to (e.code?.let { JsonPrimitive(it) } ?: JsonNull))),
        )
    } catch (e: Exception) {
        TestResult(Verdict.INCONCLUSIVE, reason = "${e::class.simpleName}: ${e.message}")
    }
}

package com.edgecam.camera.probe

import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class RunSequencerTest {
    private class Handle(val name: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sequencer = RunSequencer<Handle>(scope)
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private suspend fun awaitIdle() = withTimeout(5_000) { sequencer.running.first { !it } }

    @Test
    fun secondStartWaitsForFirstCleanupBeforeItsBodyBegins() = runBlocking<Unit> {
        val firstBodyStarted = CompletableDeferred<Unit>()
        sequencer.start(Handle("one"), cleanup = {
            delay(200)
            events += "cleanup one"
        }) {
            events += "body one"
            firstBodyStarted.complete(Unit)
            awaitCancellation()
        }
        firstBodyStarted.await()
        sequencer.cancel()
        sequencer.start(Handle("two"), cleanup = { events += "cleanup two" }) { events += "body two" }
        awaitIdle()
        assertEquals(listOf("body one", "cleanup one", "body two", "cleanup two"), events.toList())
    }

    @Test
    fun cleanupOfOldRunDoesNotClearNewerHandle() = runBlocking<Unit> {
        val firstBodyStarted = CompletableDeferred<Unit>()
        val oldHandle = Handle("one")
        val newHandle = Handle("two")
        val secondBodyStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        sequencer.start(oldHandle, cleanup = { delay(100) }) {
            firstBodyStarted.complete(Unit)
            awaitCancellation()
        }
        firstBodyStarted.await()
        sequencer.cancel()
        sequencer.start(newHandle) {
            secondBodyStarted.complete(Unit)
            release.await()
        }
        assertSame(newHandle, sequencer.handle)
        secondBodyStarted.await()
        // The old run's cleanup has finished by now; the newer run's handle and running flag must be intact.
        assertSame(newHandle, sequencer.handle)
        assertTrue(sequencer.running.value)
        release.complete(Unit)
        awaitIdle()
        assertNull(sequencer.handle)
    }

    @Test
    fun runningIsTrueFromStartUntilCleanupCompletes() = runBlocking<Unit> {
        val cleanupEntered = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        assertFalse(sequencer.running.value)
        sequencer.start(Handle("one"), cleanup = {
            cleanupEntered.complete(Unit)
            finishCleanup.await()
        }) { }
        assertTrue(sequencer.running.value)
        cleanupEntered.await()
        assertTrue(sequencer.running.value, "running must stay true while cleanup is unfinished")
        finishCleanup.complete(Unit)
        awaitIdle()
        assertFalse(sequencer.running.value)
    }

    @Test
    fun cancelledRunStillRunsCleanup() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        sequencer.start(Handle("one"), cleanup = { events += "cleanup" }) {
            started.complete(Unit)
            awaitCancellation()
        }
        started.await()
        sequencer.cancel()
        awaitIdle()
        assertEquals(listOf("cleanup"), events.toList())
    }
}

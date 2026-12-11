package com.edgecam.camera.hdr

import com.edgecam.camera.CameraFailure
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** Final review T11: ZslSession.open never waits forever on a quitting camera thread. */
class OpenWaitsTest {
    @Test
    fun aFailedPost_throwsCameraClosed_atOnce() = runTest {
        val waits = OpenWaits()
        var ran = false
        val failure = assertFailsWith<CameraFailure> {
            waits.runPosted({ false }, 5_000, "late") { ran = true }
        }
        assertEquals("camera closed", failure.message)
        assertEquals(0, testScheduler.currentTime, "no wait at all")
        assertTrue(!ran)
    }

    @Test
    fun aPostedTask_runsAndCompletes_orRethrowsItsFailure() = runTest {
        val waits = OpenWaits()
        var ran = false
        waits.runPosted({ it.run(); true }, 5_000, "late") { ran = true }
        assertTrue(ran)
        val failure = assertFailsWith<CameraFailure> {
            waits.runPosted({ it.run(); true }, 5_000, "late") { throw CameraFailure(3, "submit failed") }
        }
        assertEquals("submit failed", failure.message)
    }

    @Test
    fun aPostThatNeverRuns_isBoundedByTheTimeout() = runTest {
        val waits = OpenWaits()
        val failure = assertFailsWith<CameraFailure> { waits.runPosted({ true }, 5_000, "did not start") {} }
        assertEquals("did not start", failure.message)
        assertEquals(5_000, testScheduler.currentTime)
    }

    @Test
    fun closeAll_releasesAWaitInProgress_andLaterWaitsFailAtOnce() = runTest {
        val waits = OpenWaits()
        val pending = async { runCatching { waits.await(CompletableDeferred<Unit>(), 10_000, "late") } }
        launch { delay(100); waits.closeAll() }
        assertEquals("camera closed", pending.await().exceptionOrNull()?.message)
        assertEquals(100, testScheduler.currentTime)
        val after = assertFailsWith<CameraFailure> { waits.await(CompletableDeferred<Unit>(), 10_000, "late") }
        assertEquals("camera closed", after.message)
    }
}

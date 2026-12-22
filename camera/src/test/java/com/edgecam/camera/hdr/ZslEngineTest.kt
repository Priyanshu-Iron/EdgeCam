package com.edgecam.camera.hdr

import com.edgecam.camera.CameraFailure
import com.edgecam.core.hdr.FramePool
import com.edgecam.core.hdr.RingEntry
import com.edgecam.core.hdr.ZslRing
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ZslEngineTest {
    /** A fake capture result: the exposure it reports and the long request it belongs to (null = repeating). */
    private data class Res(val exposureNs: Long = 10_000_000, val iso: Int = 100, val longId: Long? = null)

    private val baseFrames = 4
    private val pool = FramePool(2 * baseFrames + 1, 16)
    private val ring = ZslRing<Long>(baseFrames, pool)

    private fun TestScope.engine(maxPendingImages: Int = 4, frameDurationNs: Long = 100) = ZslEngine<Res, Long>(
        ring = ring,
        describe = { ts, r, buf ->
            assertEquals(ts.toByte(), buf.get(0), "describe sees the copied pixels")
            ZslEngine.Described(RingEntry(ts, r.exposureNs, r.iso, true), ts, r.longId)
        },
        clockNs = { testScheduler.currentTime * 1_000_000 },
        frameDurationNs = { frameDurationNs },
        maxPendingImages = maxPendingImages,
    )

    private fun ZslEngine<Res, Long>.frame(ts: Long, r: Res = Res()) {
        onImage(ts) { it.put(0, ts.toByte()) }
        onResult(ts, r)
    }

    private fun stamps() = ring.entries().map { it.timestampNs }

    @Test
    fun imageThenResult_andResultThenImage_bothCommit() = runTest {
        val e = engine()
        e.onImage(1) { it.put(0, 1) }
        assertEquals(emptyList(), stamps())
        e.onResult(1, Res())
        e.onResult(2, Res())
        assertEquals(listOf(1L), stamps())
        e.onImage(2) { it.put(0, 2) }
        assertEquals(listOf(1L, 2L), stamps())
    }

    @Test
    fun imagesWithoutResult_beyondTheLimit_areAbandoned() = runTest {
        val e = engine(maxPendingImages = 2)
        for (ts in 1L..5L) e.onImage(ts) { it.put(0, ts.toByte()) }
        assertEquals(pool.capacity - 2, pool.free)
        e.onResult(5, Res())
        assertEquals(listOf(5L), stamps())
    }

    @Test
    fun failedCapture_abandonsItsImage() = runTest {
        val e = engine()
        e.onImage(1) { }
        e.onFailed(1)
        assertEquals(pool.capacity, pool.free)
        e.onResult(1, Res())
        assertEquals(emptyList(), stamps())
    }

    @Test
    fun copyFailure_abandonsTheBuffer() = runTest {
        val e = engine()
        assertFailsWith<IllegalStateException> { e.onImage(1) { error("bad plane") } }
        assertEquals(pool.capacity, pool.free)
    }

    @Test
    fun describeFailure_abandonsTheBuffer() = runTest {
        val e = ZslEngine<Res, Long>(ring, { _, _, _ -> error("no exposure") }, { 0L }, { 100L })
        e.onImage(1) { }
        assertFailsWith<IllegalStateException> { e.onResult(1, Res()) }
        assertEquals(pool.capacity, pool.free)
    }

    @Test
    fun failureBeforeImage_abandonsTheImageOnArrival() = runTest {
        val e = engine()
        e.onFailed(1)
        assertEquals(false, e.onImage(1) { })
        assertEquals(pool.capacity, pool.free)
        e.frame(2)
        assertEquals(listOf(2L), stamps())
    }

    @Test
    fun loneOrphan_agesOutWithoutFlickeringTheShutter() = runTest {
        val e = engine(frameDurationNs = 100)
        for (ts in 1L..4L) e.frame(ts * 100)
        e.onImage(500) { } // its result never comes
        e.frame(600)
        e.frame(700)
        assertEquals(pool.capacity - 4 - 1, pool.free, "still within 2 frame durations of 700")
        assertTrue(e.canShoot(baseFrames + 1))
        e.frame(800)
        assertEquals(pool.capacity - ring.entries().size, pool.free)
        assertTrue(e.canShoot(baseFrames + 1))
        e.close()
        assertEquals(pool.capacity, pool.free)
    }

    @Test
    fun loneOrphan_isFreedAfterFourNewerResults_whateverTheFrameDuration() = runTest {
        val e = engine(frameDurationNs = 1_000_000_000_000)
        e.onImage(100) { }
        for (ts in 2L..4L) e.frame(ts * 100)
        assertEquals(pool.capacity - 4, pool.free)
        e.frame(500)
        assertEquals(pool.capacity - 4, pool.free, "orphan freed, ring holds 4")
        assertEquals(listOf(200L, 300L, 400L, 500L), stamps())
        e.close()
        assertEquals(pool.capacity, pool.free)
    }

    @Test
    fun resultThatComesBeforeItsImage_isNotAgedOut() = runTest {
        val e = engine(frameDurationNs = 100)
        e.onResult(100, Res())
        e.onResult(200, Res())
        e.onImage(100) { it.put(0, 100.toByte()) }
        e.onImage(200) { it.put(0, 200.toByte()) }
        assertEquals(listOf(100L, 200L), stamps())
    }

    @Test
    fun secondImageWithTheSameTimestamp_isAbandoned() = runTest {
        val e = engine()
        e.onImage(1) { it.put(0, 1) }
        e.onImage(1) { it.put(0, 1) }
        e.onResult(1, Res())
        assertEquals(listOf(1L), stamps())
        e.close()
        assertEquals(pool.capacity, pool.free)
    }

    @Test
    fun close_abandonsPendingImages_drainsTheRing_andIgnoresLaterFrames() = runTest {
        val e = engine()
        for (ts in 1L..6L) e.frame(ts)
        e.onImage(7) { }
        e.close()
        assertEquals(pool.capacity, pool.free)
        assertEquals(emptyList(), stamps())
        e.frame(8)
        assertEquals(pool.capacity, pool.free)
    }

    @Test
    fun ready_returnsDetachedFramesWithoutWaiting() = runTest {
        val e = engine()
        for (ts in 1L..6L) e.frame(ts * 100)
        val shot = e.collect(shutterNs = 650, frames = baseFrames, longId = null)
        assertEquals(listOf(300L, 400L, 500L, 600L), shot.base.map { it.entry.timestampNs })
        assertNull(shot.long)
        assertEquals(emptyList(), shot.warnings)
        assertEquals(0, testScheduler.currentTime)
        assertEquals(emptyList(), stamps())
        assertEquals(pool.capacity - 4, pool.free)
        shot.base.forEach { it.release() }
        assertEquals(pool.capacity, pool.free)
    }

    @Test
    fun wait_detachesHaveAtOnce_thenClaimsPostShutterMatchingFramesAsTheyCommit() = runTest {
        val e = engine()
        e.frame(100, Res(exposureNs = 20_000_000)) // old plan
        e.frame(200)
        val shot = async { e.collect(shutterNs = 250, frames = baseFrames, longId = null) }
        testScheduler.runCurrent()
        assertEquals(listOf(100L), stamps(), "the matching pre-shutter frame left the ring at once")
        launch {
            delay(100); e.frame(300, Res(exposureNs = 5_000_000)) // does not match
            delay(100); e.frame(400)
            delay(100); e.frame(500)
            delay(100); e.frame(600)
        }
        val s = shot.await()
        assertEquals(listOf(200L, 400L, 500L), s.base.map { it.entry.timestampNs })
        assertEquals(300, testScheduler.currentTime)
        assertTrue(300L in stamps())
        s.base.forEach { it.release() }
    }

    @Test
    fun wait_givesUpAfterOneSecond_withWhatItHas() = runTest {
        val e = engine()
        e.frame(100)
        val shot = async { e.collect(shutterNs = 150, frames = baseFrames, longId = null) }
        launch { delay(500); e.frame(200) }
        val s = shot.await()
        assertEquals(listOf(100L, 200L), s.base.map { it.entry.timestampNs })
        assertEquals(1_000, testScheduler.currentTime)
        s.base.forEach { it.release() }
    }

    @Test
    fun empty_failsNoFrames() = runTest {
        val e = engine()
        val failure = assertFailsWith<CameraFailure> { e.collect(shutterNs = 50, frames = baseFrames, longId = null) }
        assertEquals("no frames", failure.message)
        assertEquals(pool.capacity, pool.free)
    }

    @Test
    fun longFrame_isTakenWhenItsIdMatches_otherLongFramesAreReleased() = runTest {
        val e = engine()
        for (ts in 1L..4L) e.frame(ts * 100)
        val shot = async { e.collect(shutterNs = 450, frames = baseFrames, longId = 7) }
        launch {
            delay(100); e.frame(500, Res(exposureNs = 40_000_000, longId = 6)) // a late one from an earlier shot
            delay(200); e.frame(600, Res(exposureNs = 40_000_000, longId = 7))
        }
        val s = shot.await()
        assertEquals(600L, s.long?.entry?.timestampNs)
        assertEquals(300_000_000L, s.longArrivedNs)
        assertEquals(emptyList(), s.warnings)
        assertTrue(500L !in stamps() && 600L !in stamps())
        s.base.forEach { it.release() }
        s.long!!.release()
        e.close()
        assertEquals(pool.capacity, pool.free)
    }

    @Test
    fun longFrame_missingAfterOneAndAHalfSeconds_givesTheWarning_andALateOneIsReleased() = runTest {
        val e = engine()
        for (ts in 1L..4L) e.frame(ts * 100)
        val s = e.collect(shutterNs = 450, frames = baseFrames, longId = 3)
        assertEquals(1_500, testScheduler.currentTime)
        assertNull(s.long)
        assertEquals(listOf("long frame did not arrive"), s.warnings)
        e.frame(900, Res(exposureNs = 40_000_000, longId = 3))
        assertTrue(900L !in stamps())
        s.base.forEach { it.release() }
        e.close()
        assertEquals(pool.capacity, pool.free)
    }

    @Test
    fun close_duringAWait_failsTheShot_andReleasesItsFrames() = runTest {
        val e = engine()
        e.frame(100)
        val shot = async { runCatching { e.collect(shutterNs = 150, frames = baseFrames, longId = 1) } }
        launch { delay(200); e.close() }
        val failure = shot.await().exceptionOrNull()
        assertTrue(failure is CameraFailure, "got $failure")
        assertEquals(pool.capacity, pool.free)
    }

    @Test
    fun onlyOneShotAtATime() = runTest {
        val e = engine()
        e.frame(100)
        val first = async { e.collect(shutterNs = 150, frames = baseFrames, longId = null) }
        testScheduler.runCurrent()
        assertFailsWith<IllegalStateException> { e.collect(shutterNs = 150, frames = baseFrames, longId = null) }
        first.await().base.forEach { it.release() }
    }

    @Test
    fun ringFps_isTheMedianIntervalOverTheLast30Frames_longFramesExcluded() = runTest {
        val e = engine()
        assertEquals(0.0, e.ringFps())
        var ts = 0L
        repeat(40) { i ->
            ts += if (i % 10 == 0) 100_000_000 else 33_333_333
            e.frame(ts)
            ring.detach(listOf(ts)).single().release()
        }
        e.frame(ts + 1, Res(longId = 1))
        assertEquals(1e9 / 33_333_333, e.ringFps(), 1e-6)
    }

    @Test
    fun wait_withALongFrameBetweenBaseFrames_ordersTheShotByTimestamp() = runTest {
        // Final review I2: in the Wait path a base frame queued behind the long request has a later timestamp than it.
        val e = engine()
        e.frame(100)
        val shot = async { e.collect(shutterNs = 150, frames = baseFrames, longId = 9) }
        launch {
            delay(100); e.frame(200)
            delay(100); e.frame(300, Res(exposureNs = 40_000_000, longId = 9))
            delay(100); e.frame(400)
        }
        val s = shot.await()
        assertEquals(listOf(100L, 200L, 400L), s.base.map { it.entry.timestampNs })
        assertEquals(300L, s.long?.entry?.timestampNs)
        assertEquals(listOf(100L, 200L, 300L, 400L), s.ordered().map { it.entry.timestampNs }, "strictly ascending")
        assertEquals(listOf(100L, 200L, 400L), s.ordered(keepLong = false).map { it.entry.timestampNs })
        s.release()
        e.close()
        assertEquals(pool.capacity, pool.free)
    }

    @Test
    fun previewOverlapDoesNotHideARealShotOrBlockAnIdleShutter() = runTest {
        val e = engine()
        for (ts in 1L..4L) e.frame(ts)
        e.onImage(5) { it.put(0, 5) }
        e.onImage(6) { it.put(0, 6) }
        assertTrue(e.canShoot(baseFrames + 1))
        val shot = e.collect(4, baseFrames, null)
        e.onResult(5, Res())
        e.onResult(6, Res())
        e.frame(7)
        e.frame(8)
        e.onImage(9) { it.put(0, 9) }
        assertEquals(false, e.canShoot(baseFrames + 1))
        shot.release()
        assertTrue(e.canShoot(baseFrames + 1))
        e.close()
        assertEquals(pool.capacity, pool.free)
    }

    @Test
    fun canShoot_needsRingFramesAsWellAsFreeBuffers() = runTest {
        // Right after open the pool is full but the ring is empty: a press would only fail with "no frames".
        val e = engine()
        assertEquals(false, e.canShoot(baseFrames + 1))
        e.frame(100)
        e.frame(200)
        assertEquals(false, e.canShoot(baseFrames + 1))
        e.frame(300)
        assertTrue(e.canShoot(baseFrames + 1))
    }

    @Test
    fun target_isTheRingFrameTheSelectionMatches() = runTest {
        val e = engine()
        assertNull(e.target(1_000))
        e.frame(100, Res(exposureNs = 20_000_000))
        e.frame(200, Res(exposureNs = 20_000_000))
        e.frame(300, Res(exposureNs = 5_000_000))
        assertEquals(20_000_000L, e.target(250)?.exposureNs)
        assertEquals(5_000_000L, e.target(350)?.exposureNs)
    }
}

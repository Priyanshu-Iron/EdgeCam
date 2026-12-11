package com.edgecam.core.hdr

import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ZslRingTest {
    private fun pool(n: Int = 17) = FramePool(n, 16) { ByteBuffer.allocate(it) }
    private fun entry(i: Long) = RingEntry(i, 5_000_000L, 100, true)
    private fun ZslRing<Int>.push(i: Long): ByteBuffer {
        val b = bufferForNext()!!
        commit(b, entry(i), i.toInt())
        return b
    }

    @Test
    fun fullLifecycle() {
        val pool = pool()
        val ring = ZslRing<Int>(8, pool)
        for (i in 0L until 20) ring.push(i)
        assertEquals((12L..19L).toList(), ring.entries().map { it.timestampNs })
        assertEquals(9, pool.free)
        assertTrue(ring.canShoot(9))

        val long = pool.acquire()!!
        assertEquals(8, pool.free)
        val frames = ring.detach((12L..19L).toList())
        assertEquals((12L..19L).toList(), frames.map { it.entry.timestampNs })
        assertEquals((12..19).toList(), frames.map { it.payload })
        assertTrue(ring.entries().isEmpty())
        assertEquals(8, pool.free)

        for (i in 20L until 28) ring.push(i)
        assertEquals(0, pool.free)
        assertFalse(ring.canShoot(9))

        frames.forEach { it.release() }
        pool.release(long)
        assertEquals(9, pool.free)
        assertTrue(ring.canShoot(9))
    }

    @Test
    fun emptyPoolReusesOldestRingBuffer() {
        val pool = pool(3)
        val ring = ZslRing<Int>(3, pool)
        val bufs = (0L until 3).map { ring.push(it) }
        assertEquals(0, pool.free)
        val b = ring.bufferForNext()
        assertSame(bufs[0], b)
        assertEquals(listOf(1L, 2L), ring.entries().map { it.timestampNs })
        ring.commit(b!!, entry(3), 3)
        assertEquals(listOf(1L, 2L, 3L), ring.entries().map { it.timestampNs })
        assertEquals(0, pool.free)
    }

    @Test
    fun nullOnlyWhenPoolAndRingAreEmpty() {
        val pool = pool(1)
        val ring = ZslRing<Int>(2, pool)
        val held = pool.acquire()!!
        assertNull(ring.bufferForNext())
        pool.release(held)
        assertNotNull(ring.bufferForNext())
    }

    @Test
    fun abandonReturnsTheBuffer() {
        val pool = pool(2)
        val ring = ZslRing<Int>(2, pool)
        val b = ring.bufferForNext()!!
        assertEquals(1, pool.free)
        ring.abandon(b)
        assertEquals(2, pool.free)
    }

    @Test
    fun detachedReleaseIsIdempotent() {
        val pool = pool(2)
        val ring = ZslRing<Int>(2, pool)
        ring.push(1)
        val f = ring.detach(listOf(1)).single()
        assertEquals(1, pool.free)
        f.release(); f.release()
        assertEquals(2, pool.free)
    }

    @Test
    fun detachOfUnknownTimestampChangesNothing() {
        val pool = pool(3)
        val ring = ZslRing<Int>(3, pool)
        ring.push(1); ring.push(2)
        assertFailsWith<IllegalArgumentException> { ring.detach(listOf(1, 99)) }
        assertEquals(listOf(1L, 2L), ring.entries().map { it.timestampNs })
    }

    @Test
    fun detachKeepsRequestedOrder() {
        val ring = ZslRing<Int>(4, pool(5))
        for (i in 1L..4) ring.push(i)
        assertEquals(listOf(3L, 1L), ring.detach(listOf(3, 1)).map { it.entry.timestampNs })
        assertEquals(listOf(2L, 4L), ring.entries().map { it.timestampNs })
    }

    @Test
    fun misuseOfBuffersThrowsAtTheCall() {
        val pool = pool(3)
        val ring = ZslRing<Int>(2, pool)
        val b = ring.bufferForNext()!!
        ring.abandon(b)
        assertFailsWith<IllegalArgumentException> { ring.commit(b, entry(1), 1) }
        assertFailsWith<IllegalArgumentException> { ring.abandon(b) }
        val c = ring.bufferForNext()!!
        ring.commit(c, entry(2), 2)
        assertFailsWith<IllegalArgumentException> { ring.commit(c, entry(3), 3) }
        assertFailsWith<IllegalArgumentException> { ring.commit(ByteBuffer.allocate(16), entry(4), 4) }
        assertFailsWith<IllegalArgumentException> { ring.abandon(ByteBuffer.allocate(16)) }
        assertEquals(listOf(2L), ring.entries().map { it.timestampNs })
        assertEquals(2, pool.free)
    }

    @Test
    fun selectAndDetachSurvivesCommitsBetweenSelectAndDetach() {
        // frames == capacity: in the old three-step API a commit after select evicted the oldest selected frame.
        val pool = pool(17)
        val ring = ZslRing<Int>(8, pool)
        for (i in 1L..8) ring.push(i * 10)
        val shot = ring.selectAndDetach(shutterNs = 1000, frames = 8)
        assertEquals(Selection.Ready((1L..8).map { it * 10 }), shot.selection)
        ring.push(1001)   // a commit landing afterwards cannot evict what was detached
        ring.push(1002)
        assertEquals((1L..8).map { it * 10 }, shot.frames.map { it.entry.timestampNs })
        assertEquals(listOf(1001L, 1002L), ring.entries().map { it.timestampNs })
        shot.frames.forEach { it.release() }
        ring.detach(listOf(1001, 1002)).forEach { it.release() }
        assertEquals(17, pool.free)
    }

    @Test
    fun selectAndDetachWaitTakesHaveAndEmptyTakesNothing() {
        val pool = pool(5)
        val ring = ZslRing<Int>(4, pool)
        assertEquals(Selection.Empty, ring.selectAndDetach(100, 4).selection)
        ring.commit(ring.bufferForNext()!!, RingEntry(10, 1_000_000L, 100, true), 0)
        val shot = ring.selectAndDetach(100, 4)
        assertEquals(Selection.Wait(listOf(10L), 2, 1_000_000L, 100), shot.selection)
        assertEquals(listOf(10L), shot.frames.map { it.entry.timestampNs })
        assertTrue(ring.entries().isEmpty())
        shot.frames.forEach { it.release() }
        assertEquals(5, pool.free)
    }

    @Test
    fun concurrentProducerAndShooterReturnEveryBuffer() {
        val pool = pool(17)
        val ring = ZslRing<Int>(8, pool)
        val ex = Executors.newFixedThreadPool(2)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val errors = AtomicInteger()
        val shots = AtomicInteger()
        val start = CountDownLatch(1)
        val producer = ex.submit {
            start.await()
            var ts = 0L
            while (!stop.get()) {
                val b = ring.bufferForNext() ?: continue
                ts++
                b.putLong(0, ts)
                ring.commit(b, entry(ts), ts.toInt())
            }
        }
        val shooter = ex.submit {
            try {
                start.await()
                repeat(3_000) {
                    if (ring.canShoot(9)) {
                        val long = pool.acquire()
                        val shot = ring.selectAndDetach(Long.MAX_VALUE, 8, 3)
                        shots.incrementAndGet()
                        // Contents must still be the stamp written at commit, while we hold them.
                        shot.frames.forEach { f ->
                            if (f.payload.toLong() != f.entry.timestampNs || f.buffer.getLong(0) != f.entry.timestampNs) {
                                errors.incrementAndGet()
                            }
                        }
                        Thread.yield()
                        shot.frames.forEach { f -> if (f.buffer.getLong(0) != f.entry.timestampNs) errors.incrementAndGet() }
                        shot.frames.forEach { it.release() }
                        if (long != null) pool.release(long)
                    }
                }
            } finally {
                stop.set(true)
            }
        }
        start.countDown()
        shooter.get(60, TimeUnit.SECONDS)
        producer.get(60, TimeUnit.SECONDS)
        ex.shutdown()
        assertEquals(0, errors.get())
        assertTrue(shots.get() > 0)
        ring.detach(ring.entries().map { it.timestampNs }).forEach { it.release() }
        assertEquals(17, pool.free)
    }

    @Test
    fun canShootWithMinFrames_needsCompleteRingFrames_andTargetIsTheNewestBeforeTheShutter() {
        val ring = ZslRing<Int>(8, pool())
        assertTrue(ring.canShoot(9), "no minimum: the pool alone")
        assertFalse(ring.canShoot(9, minFrames = 3), "empty ring after open")
        assertEquals(null, ring.target(100))
        for (i in 0L until 3) ring.push(i)
        assertTrue(ring.canShoot(9, minFrames = 3))
        assertEquals(2L, ring.target(100)?.timestampNs)
        assertEquals(1L, ring.target(1)?.timestampNs)
    }
}

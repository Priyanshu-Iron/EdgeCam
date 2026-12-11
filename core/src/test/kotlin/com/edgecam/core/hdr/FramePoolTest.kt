package com.edgecam.core.hdr

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FramePoolTest {
    private fun pool(n: Int = 3) = FramePool(n, 16) { ByteBuffer.allocate(it) }

    @Test
    fun exhaustionAndRelease() {
        val p = pool()
        val b = List(3) { assertNotNull(p.acquire()) }
        assertNull(p.acquire())
        assertEquals(0, p.free)
        p.release(b[0])
        assertEquals(1, p.free)
    }

    @Test
    fun doubleReleaseThrows() {
        val p = pool()
        val b = p.acquire()!!
        p.release(b)
        assertFailsWith<IllegalArgumentException> { p.release(b) }
        assertEquals(3, p.free)
    }

    @Test
    fun foreignBufferThrows() {
        val p = pool()
        assertFailsWith<IllegalArgumentException> { p.release(ByteBuffer.allocate(16)) }
        // A duplicate shares content but is not a pool buffer.
        val b = p.acquire()!!
        assertFailsWith<IllegalArgumentException> { p.release(b.duplicate()) }
    }

    @Test
    fun buffersAreClearedAndLittleEndian() {
        val p = pool(1)
        val b = p.acquire()!!
        b.putInt(7); b.order(ByteOrder.BIG_ENDIAN)
        p.release(b)
        val c = p.acquire()!!
        assertEquals(0, c.position())
        assertEquals(16, c.limit())
        assertEquals(ByteOrder.LITTLE_ENDIAN, c.order())
    }

    @Test
    fun defaultAllocatorIsDirect() {
        assertTrue(FramePool(1, 16).acquire()!!.isDirect)
    }

    @Test
    fun concurrentUseNeverHandsOutABufferTwice() {
        val p = pool(5)
        val held = Collections.newSetFromMap(IdentityHashMap<ByteBuffer, Boolean>())
        val dup = AtomicInteger()
        val threads = 8
        val ex = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val futures = List(threads) {
            ex.submit {
                start.await()
                repeat(5_000) {
                    val b = p.acquire()
                    if (b != null) {
                        if (!synchronized(held) { held.add(b) }) dup.incrementAndGet()
                        synchronized(held) { held.remove(b) }
                        p.release(b)
                    }
                }
            }
        }
        start.countDown()
        ex.shutdown()
        futures.forEach { it.get(30, TimeUnit.SECONDS) }
        assertEquals(0, dup.get())
        assertEquals(5, p.free)
    }

    @Test
    fun constructorValidation() {
        assertFailsWith<IllegalArgumentException> { FramePool(0, 16) { ByteBuffer.allocate(it) } }
        assertFailsWith<IllegalArgumentException> { FramePool(1, 0) { ByteBuffer.allocate(it) } }
        val same = ByteBuffer.allocate(16)
        assertFailsWith<IllegalArgumentException> { FramePool(2, 16) { same } }
        assertFailsWith<IllegalArgumentException> { FramePool(1, 16) { ByteBuffer.allocate(8) } }
    }
}

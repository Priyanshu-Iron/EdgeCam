package com.edgecam.camera.hdr

import java.util.concurrent.Executor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LatestResultTest {
    private val queue = ArrayDeque<Runnable>()
    private val results = LatestResult<Int>(Executor { queue.addLast(it) })
    private val seen = mutableListOf<Int?>()

    @Test fun offerNeverRunsTheMeasurementOnTheCaller() {
        results.offer { 1 }
        assertFalse(results.take(seen::add))
        queue.removeFirst().run()
        assertTrue(results.take(seen::add))
        assertFalse(results.take(seen::add))
        assertEquals(listOf<Int?>(1), seen)
    }

    @Test fun skipsWhileBusyAndRecoversAfterFailure() {
        results.offer { error("bad frame") }
        results.offer { 2 }
        assertEquals(1, queue.size)
        queue.removeFirst().run()
        assertTrue(results.take(seen::add))
        results.offer { 3 }
        queue.removeFirst().run()
        assertTrue(results.take(seen::add))
        assertEquals(listOf(null, 3), seen)
    }
}

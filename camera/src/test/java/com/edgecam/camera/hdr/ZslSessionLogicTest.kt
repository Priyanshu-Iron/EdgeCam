package com.edgecam.camera.hdr

import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.HdrPlan
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class ZslSessionLogicTest {
    @Test
    fun failureAfterStart_givesTheTimestampAtOnce() {
        val t = CaptureTimestamps()
        assertNull(t.started(7, 700))
        assertEquals(700L, t.failed(7))
    }

    @Test
    fun failureBeforeStart_givesTheTimestampWhenTheStartArrives() {
        val t = CaptureTimestamps()
        assertNull(t.failed(7))
        assertNull(t.started(6, 600))
        assertEquals(700L, t.started(7, 700))
        assertNull(t.started(8, 800))
    }

    @Test
    fun resultWithoutTimestamp_matchesOnlyByFrameNumber() {
        val t = CaptureTimestamps()
        t.started(7, 700)
        assertEquals(700L, t.resultWithoutTimestamp(7))
        assertNull(t.resultWithoutTimestamp(8), "unknown frame: left to the engine's aging")
    }

    private fun plan(exposureNs: Long) = HdrPlan(
        ExposurePart(exposureNs, 100), null, 33_333_333, null, 1.0, 0.0, 100, false, false,
    )

    @Test
    fun focusQueuedBeforeAMeterChange_endsOnTheNewestPlan() {
        var current = plan(10_000_000)
        val queue = ArrayDeque<() -> Unit>()
        val sent = ArrayList<Triple<Long, String?, Boolean>>()
        val u = RepeatingUpdater<String>({ current }, { queue.addLast(it) }) { p, region, trigger ->
            sent += Triple(p.base.exposureNs, region, trigger)
        }
        u.focus("centre")          // UI thread: queued
        current = plan(5_000_000)  // camera thread: metering changed the plan...
        u.refresh()                // ...and asks for the repeating request
        while (queue.isNotEmpty()) queue.removeFirst()()
        assertEquals(
            listOf<Triple<Long, String?, Boolean>>(
                Triple(5_000_000L, "centre", false),
                Triple(5_000_000L, "centre", true),
                Triple(5_000_000L, "centre", false),
            ),
            sent,
        )
    }

    @Test
    fun metersChangeAfterFocusRan_keepsTheRegion() {
        var current = plan(10_000_000)
        val sent = ArrayList<Pair<Long, String?>>()
        val u = RepeatingUpdater<String>({ current }, { it() }) { p, region, trigger -> if (!trigger) sent += p.base.exposureNs to region }
        u.refresh()
        u.focus("left")
        current = plan(20_000_000)
        u.refresh()
        assertEquals(listOf<Pair<Long, String?>>(10_000_000L to null, 10_000_000L to "left", 20_000_000L to "left"), sent)
    }
}

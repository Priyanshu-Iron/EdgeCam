package com.edgecam.camera.hdr

import com.edgecam.core.hdr.ExposurePart
import com.edgecam.core.hdr.RingEntry
import com.edgecam.core.hdr.ZslSelector
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

/** Final review I1: a long frame planned for a new base exposure, while the ring still holds the old one. */
class LongFrameGateTest {
    private val min = 1.5

    /** The ring at the old plan (10 ms ISO 100); the new plan is 0.7 stop darker (6 ms) with a long frame of 2x (12 ms). */
    private val oldRing = (1..6).map { RingEntry(it * 33_000_000L, 10_000_000, 100, true) }
    private val newLong = ExposurePart(12_000_000, 100)

    @Test
    fun ringAtTheOldExposure_andADarkerNewPlan_skipsTheLongFrame() {
        val target = ZslSelector.target(oldRing, shutterNs = 200_000_000)
        val start = LongFrameGate.atPress(newLong, bracket = true, target = target, minRatio = min)
        assertEquals(LongFrameGate.Start.Skip("long frame dropped: exposure ratio 1.20 below 1.50"), start)
    }

    @Test
    fun ringAtTheNewExposure_requestsTheLongFrame() {
        val ring = oldRing + RingEntry(240_000_000, 6_000_000, 100, true)
        val target = ZslSelector.target(ring, shutterNs = 250_000_000)
        assertEquals(LongFrameGate.Start.Request, LongFrameGate.atPress(newLong, true, target, min))
    }

    @Test
    fun noLongPlanned_bracketingOff_orAnEmptyRing_takeNoLongFrame() {
        val target = oldRing.last()
        assertEquals(LongFrameGate.Start.None, LongFrameGate.atPress(null, true, target, min))
        assertEquals(LongFrameGate.Start.None, LongFrameGate.atPress(newLong, false, target, min))
        assertEquals(LongFrameGate.Start.None, LongFrameGate.atPress(newLong, true, null, min))
    }

    @Test
    fun afterCollect_dropsALongFrameTooCloseToTheCollectedBase() {
        val base = RingEntry(100, 10_000_000, 100, true)
        assertEquals(
            "long frame dropped: exposure ratio 1.20 below 1.50",
            LongFrameGate.afterCollect(RingEntry(200, 12_000_000, 100, true), base, min),
        )
        assertNull(LongFrameGate.afterCollect(RingEntry(200, 15_000_000, 100, true), base, min), "exactly 1.5 is kept")
        assertEquals(
            "long frame dropped: exposure ratio undefined below 1.50",
            LongFrameGate.afterCollect(RingEntry(200, 0, 0, false), base, min),
            "a long frame without exposure metadata cannot be fused",
        )
        assertNull(LongFrameGate.afterCollect(null, base, min))
    }
}

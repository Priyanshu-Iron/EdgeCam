package com.edgecam.core.night

import kotlin.math.max

object PoolSizing {
    /** Shared frame pool capacity: HDR needs 2 bursts plus one, Night needs its frames plus two. */
    fun capacity(hdrBaseFrames: Int, nightMaxFrames: Int): Int = max(2 * hdrBaseFrames + 1, nightMaxFrames + 2)
}

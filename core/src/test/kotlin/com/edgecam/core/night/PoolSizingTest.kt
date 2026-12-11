package com.edgecam.core.night

import kotlin.test.Test
import kotlin.test.assertEquals

class PoolSizingTest {
    @Test fun capacity() {
        assertEquals(17, PoolSizing.capacity(8, 15))
        assertEquals(31, PoolSizing.capacity(15, 15))
        assertEquals(17, PoolSizing.capacity(4, 15))
        assertEquals(17, PoolSizing.capacity(8, 3))
    }
}

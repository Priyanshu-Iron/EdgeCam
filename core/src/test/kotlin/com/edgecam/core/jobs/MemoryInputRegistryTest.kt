package com.edgecam.core.jobs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MemoryInputRegistryTest {
    @Test fun takeReturnsOnce() {
        val r = MemoryInputRegistry<String>()
        r.put("a", "x")
        assertTrue(r.contains("a"))
        assertEquals("x", r.take("a"))
        assertNull(r.take("a"))
        assertFalse(r.contains("a"))
    }
}

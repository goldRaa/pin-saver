package com.pinsaver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JobRegistryTest {

    @Test
    fun `deduplicates same url and respects capacity`() {
        val registry = JobRegistry(capacity = 2)
        assertEquals(JobRegistry.AddResult.ADDED, registry.add("j1", "https://pinterest.com/pin/1/"))
        assertEquals(JobRegistry.AddResult.DUPLICATE, registry.add("j2", "https://pinterest.com/pin/1/"))
        assertEquals(JobRegistry.AddResult.ADDED, registry.add("j3", "https://pinterest.com/pin/2/"))
        assertEquals(JobRegistry.AddResult.FULL, registry.add("j4", "https://pinterest.com/pin/3/"))
        assertEquals(2, registry.pendingCount())
    }

    @Test
    fun `finished job frees capacity and url for re-queue`() {
        val registry = JobRegistry(capacity = 1)
        assertEquals(JobRegistry.AddResult.ADDED, registry.add("j1", "u1"))
        registry.finish("j1")
        assertEquals(0, registry.pendingCount())
        assertEquals(JobRegistry.AddResult.ADDED, registry.add("j2", "u1"))
    }

    @Test
    fun `cancel marks queued and running jobs`() {
        val registry = JobRegistry()
        registry.add("j1", "u1")
        registry.add("j2", "u2")
        registry.markRunning("j1")
        assertEquals("j1", registry.activeJobId())
        assertTrue(registry.cancel("j2"))
        assertTrue(registry.isCancelled("j2"))
        assertFalse(registry.isCancelled("j1"))
        assertTrue(registry.cancel("j1"))
        assertTrue(registry.isCancelled("j1"))
        assertFalse(registry.cancel("missing"))
    }

    @Test
    fun `finish clears cancellation flag and active id`() {
        val registry = JobRegistry()
        registry.add("j1", "u1")
        registry.markRunning("j1")
        registry.cancel("j1")
        registry.finish("j1")
        assertFalse(registry.isCancelled("j1"))
        assertEquals(null, registry.activeJobId())
        assertFalse(registry.containsUrl("u1"))
    }
}

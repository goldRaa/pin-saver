package com.pinsaver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SampleBufferTest {

    @Test
    fun `grows buffer geometrically for large samples`() {
        val buffer = SampleBuffer(SampleBuffer.MIN_BYTES)
        val initial = buffer.capacity
        assertTrue(buffer.ensure(initial + 1))
        assertEquals(initial * 2, buffer.capacity)
        assertTrue(buffer.ensure(SampleBuffer.MIN_BYTES * 4))
        assertTrue(buffer.capacity >= SampleBuffer.MIN_BYTES * 4)
    }

    @Test
    fun `does not reallocate when capacity is sufficient`() {
        val buffer = SampleBuffer(SampleBuffer.MIN_BYTES)
        val before = buffer.buffer
        assertTrue(buffer.ensure(SampleBuffer.MIN_BYTES))
        assertTrue(before === buffer.buffer)
    }

    @Test
    fun `rejects samples above safe memory cap`() {
        val buffer = SampleBuffer(SampleBuffer.MIN_BYTES)
        assertFalse(buffer.ensure(SampleBuffer.MAX_BYTES + 1))
        assertTrue(buffer.ensure(SampleBuffer.MAX_BYTES))
        assertEquals(SampleBuffer.MAX_BYTES, buffer.capacity)
    }

    @Test
    fun `initial capacity is clamped to the safe range`() {
        val empty = SampleBuffer.initialCapacity(emptyList())
        assertEquals(SampleBuffer.MIN_BYTES, empty)
        assertTrue(empty in SampleBuffer.MIN_BYTES..SampleBuffer.MAX_BYTES)
    }
}

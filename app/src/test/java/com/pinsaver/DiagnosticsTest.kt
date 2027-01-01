package com.pinsaver

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DiagnosticsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        Diagnostics.clear(context)
    }

    @Test
    fun `sanitize strips urls with tokens and control characters`() {
        val raw = "HTTP 403 для https://cdn.example.com/v.mp4?token=SECRET123&sig=abc\nnext\tline"
        val clean = Diagnostics.sanitize(raw)
        assertFalse(clean.contains("SECRET123"))
        assertFalse(clean.contains("cdn.example.com"))
        assertTrue(clean.contains("[url]"))
        assertFalse(clean.contains("\n"))
        assertFalse(clean.contains("\t"))
    }

    @Test
    fun `sanitize truncates very long messages`() {
        val clean = Diagnostics.sanitize("x".repeat(5000))
        assertEquals(400, clean.length)
    }

    @Test
    fun `record and read last error without leaking secrets`() {
        Diagnostics.record(
            context,
            stage = "download",
            error = java.io.IOException("HTTP 500 для https://secret.example/x?token=ABC"),
            format = "VIDEO_WITH_AUDIO/P720",
        )
        val last = Diagnostics.last(context)
        assertTrue(last != null)
        assertTrue(last!!.contains("download"))
        assertTrue(last.contains("IOException"))
        assertTrue(last.contains("VIDEO_WITH_AUDIO/P720"))
        assertFalse(last.contains("ABC"))
        assertFalse(last.contains("secret.example"))
    }

    @Test
    fun `clear removes stored diagnostics`() {
        Diagnostics.record(context, "api", java.io.IOException("boom"))
        Diagnostics.clear(context)
        assertNull(Diagnostics.last(context))
    }
}

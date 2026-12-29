package com.pinsaver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PinLinkParserTest {

    @Test
    fun `finds pinterest url inside shared text`() {
        val text = "Check this out! https://ru.pinterest.com/pin/673921531790235363/ 😍"
        assertEquals(
            "https://ru.pinterest.com/pin/673921531790235363/",
            PinLinkParser.findPinterestUrl(text),
        )
    }

    @Test
    fun `finds short link`() {
        assertEquals("https://pin.it/abc123", PinLinkParser.findPinterestUrl("Look https://pin.it/abc123"))
        assertEquals(true, PinLinkParser.isShortLink("https://pin.it/abc123"))
    }

    @Test
    fun `ignores non pinterest urls`() {
        assertNull(PinLinkParser.findPinterestUrl("https://example.com/pin/1/ and https://youtube.com"))
        assertNull(PinLinkParser.findPinterestUrl(null))
        assertNull(PinLinkParser.findPinterestUrl("no link here"))
    }

    @Test
    fun `extracts pin id from full and slug urls`() {
        assertEquals(
            "673921531790235363",
            PinLinkParser.pinIdFrom("https://ru.pinterest.com/pin/673921531790235363/"),
        )
        assertEquals(
            "2885187256207927",
            PinLinkParser.pinIdFrom("https://pinterest.com/pin/some-title--2885187256207927/"),
        )
        assertNull(PinLinkParser.pinIdFrom("https://pin.it/abc123"))
    }

    @Test
    fun `strips trailing punctuation from url`() {
        assertEquals(
            "https://www.pinterest.com/pin/42/",
            PinLinkParser.findPinterestUrl("(https://www.pinterest.com/pin/42/)."),
        )
    }
}

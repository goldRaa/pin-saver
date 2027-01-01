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

    @Test
    fun `rejects lookalike domains containing pinterest`() {
        assertNull(PinLinkParser.findPinterestUrl("https://pinterest.com.evil/pin/123/"))
        assertNull(PinLinkParser.findPinterestUrl("https://pinterest.evil/pin/123/"))
        assertNull(PinLinkParser.findPinterestUrl("https://evilpinterest.com/pin/123/"))
        assertNull(PinLinkParser.findPinterestUrl("https://pinterest.com-evil.net/pin/123/"))
        assertNull(PinLinkParser.pinIdFrom("https://pinterest.com.evil/pin/123/"))
    }

    @Test
    fun `accepts www mobile and regional subdomains`() {
        assertEquals(
            "https://www.pinterest.com/pin/7/",
            PinLinkParser.findPinterestUrl("https://www.pinterest.com/pin/7/"),
        )
        assertEquals(
            "https://m.pinterest.com/pin/8/",
            PinLinkParser.findPinterestUrl("see https://m.pinterest.com/pin/8/"),
        )
        assertEquals(
            "https://uk.pinterest.com/pin/9/",
            PinLinkParser.findPinterestUrl("https://uk.pinterest.com/pin/9/"),
        )
    }

    @Test
    fun `pin id is only extracted from pinterest hosts`() {
        assertNull(PinLinkParser.pinIdFrom("https://evil.example/pin/123/"))
        assertNull(PinLinkParser.pinIdFrom("https://pinterest.com.evil/pin/123/"))
        assertEquals("123", PinLinkParser.pinIdFrom("https://www.pinterest.com/pin/123/?utm_source=x"))
    }

    @Test
    fun `finds all pinterest links for batch saving`() {
        val text = "A https://www.pinterest.com/pin/1/ B https://ru.pinterest.com/pin/2/ " +
            "C https://pin.it/short C https://example.com/pin/3/ A https://www.pinterest.com/pin/1/"
        val urls = PinLinkParser.findAllPinterestUrls(text)
        assertEquals(
            listOf(
                "https://www.pinterest.com/pin/1/",
                "https://ru.pinterest.com/pin/2/",
                "https://pin.it/short",
            ),
            urls,
        )
    }

    @Test
    fun `canonical url removes tracking parameters and normalizes host`() {
        val id = PinLinkParser.pinIdFrom("https://ru.pinterest.com/pin/673921531790235363/?utm_source=share")
        assertEquals("673921531790235363", id)
        assertEquals(
            "https://www.pinterest.com/pin/673921531790235363/",
            PinLinkParser.canonicalPinUrl(id!!),
        )
    }
}

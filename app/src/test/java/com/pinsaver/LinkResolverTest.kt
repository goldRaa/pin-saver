package com.pinsaver

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LinkResolverTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // У тестах хост — 127.0.0.1, тому перевірку «це Pinterest-посилання»
    // підмінюємо на перевірку шляху, а перевірку хоста лишаємо реальною.
    private fun resolveTest(url: String, isPinUrl: (String) -> Boolean = { it.contains("/pin/") }) =
        LinkResolver.resolve(
            OkHttpClient(),
            url,
            isShort = { true },
            isPinUrl = isPinUrl,
            isAllowedHost = { true },
        )

    @Test
    fun `full pinterest url is returned without network call`() {
        val url = "https://www.pinterest.com/pin/123/"
        val resolved = LinkResolver.resolve(OkHttpClient(), url)
        assertEquals(url, resolved)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `short link is followed to canonical pin url`() {
        val finalUrl = server.url("/pin/673921531790235363/").toString()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/short") {
                    MockResponse().setResponseCode(301).addHeader("Location", finalUrl)
                } else {
                    MockResponse().setResponseCode(200)
                }
        }
        val resolved = resolveTest(server.url("/short").toString())
        assertEquals(finalUrl, resolved)
        val pinId = resolved.substringAfter("/pin/").trimEnd('/')
        assertEquals("673921531790235363", pinId)
    }

    @Test
    fun `short link falls back to GET when HEAD is refused`() {
        val finalUrl = server.url("/pin/321/").toString()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/short" && request.method == "HEAD" ->
                    MockResponse().setResponseCode(405)
                request.path == "/short" ->
                    MockResponse().setResponseCode(301).addHeader("Location", finalUrl)
                else -> MockResponse().setResponseCode(200)
            }
        }
        assertEquals(finalUrl, resolveTest(server.url("/short").toString()))
    }

    @Test
    fun `short link resolving to a foreign host is rejected without contacting it`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(301)
                    .addHeader("Location", "https://pinterest.com.evil/pin/123/")
        }
        val original = server.url("/short").toString()
        // Реальна перевірка хоста (без підміни): сторонній редірект відхиляється,
        // жодного запиту на evil-хост не робиться.
        val resolved = LinkResolver.resolve(
            OkHttpClient(),
            original,
            isShort = { true },
            isPinUrl = { it.contains("/pin/") },
        )
        assertEquals(original, resolved)
    }

    @Test
    fun `redirect loop does not hang`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(302).addHeader("Location", server.url("/loop").toString())
        }
        val original = server.url("/loop").toString()
        assertEquals(original, resolveTest(original, isPinUrl = { false }))
        assertTrue(server.requestCount <= 10)
    }

    @Test
    fun `cancelled resolution throws cancelled`() {
        try {
            LinkResolver.resolve(
                OkHttpClient(),
                "https://pin.it/abc",
                isCancelled = { true },
            )
            throw AssertionError("очікували DownloadCancelledException")
        } catch (e: DownloadCancelledException) {
            // очікувано
        }
        assertEquals(0, server.requestCount)
    }
}

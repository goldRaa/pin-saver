package com.pinsaver

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadPipelineTest {

    private val client = OkHttpClient()
    private val neverShort: (String) -> String = { error("short resolver must not be called for full URLs") }

    @Test
    fun `different url forms of the same pin resolve to one canonical identity`() {
        val forms = listOf(
            "https://www.pinterest.com/pin/123456789/",
            "https://pinterest.com/pin/123456789",
            "https://ru.pinterest.com/pin/123456789/?utm_source=share",
            "https://m.pinterest.com/pin/123456789/#fragment",
            "https://pinterest.co.uk/pin/some-title--123456789/",
            "https://www.pinterest.de/pin/123456789/?nic_v2=abc",
        )
        val resolved = forms.map { DownloadPipeline.resolvePin(client, it, resolveShort = neverShort) }
        assertEquals(1, resolved.map { it.pinId }.distinct().size)
        assertEquals("123456789", resolved.first().pinId)
        assertEquals("https://www.pinterest.com/pin/123456789/", resolved.first().canonicalUrl)
    }

    @Test
    fun `different pins keep distinct identities`() {
        val a = DownloadPipeline.resolvePin(client, "https://www.pinterest.com/pin/1/", resolveShort = neverShort)
        val b = DownloadPipeline.resolvePin(client, "https://www.pinterest.com/pin/2/", resolveShort = neverShort)
        assertNotEquals(a.pinId, b.pinId)
        assertNotEquals(a.canonicalUrl, b.canonicalUrl)
    }

    @Test
    fun `short links resolve to canonical pin and unknown resolution fails clearly`() {
        val resolved = DownloadPipeline.resolvePin(
            client,
            "https://pin.it/abc123",
            resolveShort = { "https://www.pinterest.com/pin/555/?utm_campaign=x" },
        )
        assertEquals("555", resolved.pinId)
        assertEquals("https://www.pinterest.com/pin/555/", resolved.canonicalUrl)

        assertThrows(NonRetryableException::class.java) {
            DownloadPipeline.resolvePin(client, "https://pin.it/unknown", resolveShort = { "https://example.com/nope" })
        }
        assertThrows(NonRetryableException::class.java) {
            DownloadPipeline.resolvePin(client, "https://pin.it/unresolved", resolveShort = { "https://pin.it/unresolved" })
        }
    }

    @Test
    fun `foreign and spoofed urls are rejected`() {
        listOf(
            "https://example.com/pin/123/",
            "https://pinterest.com.evil.example/pin/123/",
            "https://pin.it.evil.example/abc",
            "https://www.pinterest.com/ideas/",
            "not a url",
        ).forEach { url ->
            assertThrows("url=$url", NonRetryableException::class.java) {
                DownloadPipeline.resolvePin(client, url, resolveShort = { url })
            }
        }
    }

    @Test
    fun `cancellation stops resolution`() {
        assertThrows(DownloadCancelledException::class.java) {
            DownloadPipeline.resolvePin(client, "https://www.pinterest.com/pin/1/", isCancelled = { true })
        }
        // Скасування під час мережевого резолву короткого посилання.
        var cancelled = false
        assertThrows(DownloadCancelledException::class.java) {
            DownloadPipeline.resolvePin(
                client,
                "https://pin.it/abc",
                isCancelled = { cancelled },
                resolveShort = {
                    cancelled = true
                    "https://www.pinterest.com/pin/1/"
                },
            )
        }
    }

    @Test
    fun `batch collapses different url forms of the same pin and keeps order`() {
        val plan = DownloadPipeline.planBatch(
            listOf(
                "https://www.pinterest.com/pin/10/",
                "https://ru.pinterest.com/pin/10/?utm_source=x",
                "https://pin.it/a",
                "https://www.pinterest.com/pin/20/",
                "https://pin.it/b",
            ),
        ) { url ->
            when (url) {
                "https://pin.it/a" -> ResolvedPin("10", PinLinkParser.canonicalPinUrl("10"))
                "https://pin.it/b" -> ResolvedPin("30", PinLinkParser.canonicalPinUrl("30"))
                else -> DownloadPipeline.resolvePin(client, url, resolveShort = neverShort)
            }
        }
        assertEquals(listOf("10", "20", "30"), plan.targets.map { it.pinId })
        assertEquals(2, plan.duplicates)
        assertTrue(plan.invalid.isEmpty())
    }

    @Test
    fun `one bad batch item does not stop valid ones`() {
        val plan = DownloadPipeline.planBatch(
            listOf(
                "https://www.pinterest.com/pin/10/",
                "https://pinterest.com/ideas/",
                "https://example.com/pin/99/",
                "https://www.pinterest.com/pin/20/",
                "https://pin.it/broken",
            ),
        ) { url ->
            DownloadPipeline.resolvePin(client, url, resolveShort = { "https://www.pinterest.com/board/" })
        }
        assertEquals(listOf("10", "20"), plan.targets.map { it.pinId })
        assertEquals(
            listOf(
                "https://pinterest.com/ideas/",
                "https://example.com/pin/99/",
                "https://pin.it/broken",
            ),
            plan.invalid,
        )
    }

    @Test
    fun `batch cancelled during resolution propagates cancellation`() {
        assertThrows(DownloadCancelledException::class.java) {
            DownloadPipeline.planBatch(listOf("https://www.pinterest.com/pin/1/", "https://pin.it/x")) { url ->
                if (url.startsWith("https://pin.it")) throw DownloadCancelledException()
                ResolvedPin("1", PinLinkParser.canonicalPinUrl("1"))
            }
        }
    }
}

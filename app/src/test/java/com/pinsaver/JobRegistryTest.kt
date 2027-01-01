package com.pinsaver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class JobRegistryTest {

    private val config = DownloadConfig(
        quality = Quality.BEST,
        mode = SaveMode.VIDEO_WITH_AUDIO,
        wifiOnly = false,
        folderUri = null,
        folderName = null,
    )

    @Test
    fun `deduplicates same url and respects capacity`() {
        val registry = JobRegistry(capacity = 2)
        assertEquals(JobRegistry.AddResult.ADDED, registry.add("j1", "https://pinterest.com/pin/1/", config))
        assertEquals(JobRegistry.AddResult.DUPLICATE, registry.add("j2", "https://pinterest.com/pin/1/", config))
        assertEquals(JobRegistry.AddResult.ADDED, registry.add("j3", "https://pinterest.com/pin/2/", config))
        assertEquals(JobRegistry.AddResult.FULL, registry.add("j4", "https://pinterest.com/pin/3/", config))
        assertEquals(2, registry.pendingCount())
    }

    @Test
    fun `deduplicates different url forms of the same pin`() {
        val registry = JobRegistry()
        assertEquals(
            JobRegistry.AddResult.ADDED,
            registry.add("j1", "https://www.pinterest.com/pin/123456/", config),
        )
        // Регіональний домен, slug і tracking-параметри — той самий Pin ID.
        assertEquals(
            JobRegistry.AddResult.DUPLICATE,
            registry.add("j2", "https://ru.pinterest.com/pin/some-title--123456/?utm_source=x", config),
        )
        // Інший пін — не дублікат.
        assertEquals(
            JobRegistry.AddResult.ADDED,
            registry.add("j3", "https://www.pinterest.com/pin/654321/", config),
        )
    }

    @Test
    fun `short link deduplicated only after pin id is known`() {
        val registry = JobRegistry()
        assertEquals(JobRegistry.AddResult.ADDED, registry.add("short", "https://pin.it/abc", config))
        assertEquals(JobRegistry.AddResult.ADDED, registry.add("full", "https://www.pinterest.com/pin/777/", config))
        // Коротке посилання ще не мало Pin ID на момент add; після резолву
        // з'ясовується, що це той самий пін, що вже стоїть у черзі пізніше.
        val claim = registry.claimPinId("short", "777")
        assertTrue(claim is JobRegistry.PinClaim.Accepted)
        val dropped = (claim as JobRegistry.PinClaim.Accepted).droppedJobIds
        assertEquals(listOf("full"), dropped)
        assertEquals(1, registry.pendingCount())
    }

    @Test
    fun `earlier job keeps the pin when a later short link resolves to it`() {
        val registry = JobRegistry()
        registry.add("earlier", "https://www.pinterest.com/pin/42/", config)
        registry.add("later", "https://pin.it/x", config)
        val claim = registry.claimPinId("later", "42")
        assertEquals(JobRegistry.PinClaim.Duplicate, claim)
        assertEquals(JobRegistry.State.CANCELLED, registry.state("later"))
    }

    @Test
    fun `finished job frees capacity and url for re-queue`() {
        val registry = JobRegistry(capacity = 1)
        assertEquals(JobRegistry.AddResult.ADDED, registry.add("j1", "u1", config))
        registry.finish("j1")
        assertEquals(0, registry.pendingCount())
        assertEquals(JobRegistry.AddResult.ADDED, registry.add("j2", "u1", config))
    }

    @Test
    fun `takeNext is fifo and never runs two jobs at once`() {
        val registry = JobRegistry()
        registry.add("a", "u1", config)
        registry.add("b", "u2", config)
        registry.add("c", "u3", config)
        assertEquals("a", registry.takeNext()?.jobId)
        assertNull("поки a RUNNING, нове завдання не видається", registry.takeNext())
        assertEquals(JobRegistry.State.RUNNING, registry.state("a"))
        registry.finish("a")
        assertEquals("b", registry.takeNext()?.jobId)
        registry.finish("b")
        assertEquals("c", registry.takeNext()?.jobId)
    }

    @Test
    fun `cancel queued removes it so next queued becomes first`() {
        val registry = JobRegistry()
        registry.add("a", "u1", config)
        registry.add("b", "u2", config)
        assertTrue(registry.cancel("a"))
        assertEquals("b", registry.takeNext()?.jobId)
        assertFalse(registry.isCancelled("b"))
        assertEquals(null, registry.state("a"))
    }

    @Test
    fun `cancel running invokes hook and finish cleans state`() {
        val registry = JobRegistry()
        registry.add("j1", "https://pinterest.com/pin/1/", config)
        val job = registry.takeNext()!!
        val calls = AtomicInteger(0)
        registry.attachCancel(job.jobId) { calls.incrementAndGet() }
        assertTrue(registry.cancel("j1"))
        assertEquals(1, calls.get())
        assertTrue(registry.isCancelled("j1"))
        registry.finish("j1")
        assertFalse(registry.isCancelled("j1"))
        assertNull(registry.activeJobId())
        assertFalse(registry.containsUrl("https://pinterest.com/pin/1/"))
    }

    @Test
    fun `attach after cancel triggers hook immediately`() {
        val registry = JobRegistry()
        registry.add("j1", "u1", config)
        registry.takeNext()
        assertTrue(registry.cancel("j1"))
        val calls = AtomicInteger(0)
        registry.attachCancel("j1") { calls.incrementAndGet() }
        assertEquals(1, calls.get())
    }

    @Test
    fun `commit and cancel are mutually exclusive`() {
        val registry = JobRegistry()
        registry.add("committed", "u1", config)
        registry.takeNext()
        assertTrue(registry.tryCommit("committed"))
        assertEquals(JobRegistry.State.COMMITTED, registry.state("committed"))
        assertFalse("після commit скасувати не можна", registry.cancel("committed"))

        registry.finish("committed")
        registry.add("cancelled", "u2", config)
        registry.takeNext()
        assertTrue(registry.cancel("cancelled"))
        assertFalse("скасоване завдання не може закомітитись", registry.tryCommit("cancelled"))
    }

    @Test
    fun `concurrent adds of the same pin admit exactly one job`() {
        val registry = JobRegistry()
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val added = AtomicInteger(0)
        val variants = listOf(
            "https://www.pinterest.com/pin/999888777/",
            "https://ru.pinterest.com/pin/999888777/?utm_source=a",
            "https://m.pinterest.com/pin/title--999888777/",
            "https://pinterest.com/pin/999888777/",
            "https://pinterest.de/pin/999888777/",
            "https://www.pinterest.com/pin/999888777/?foo=1",
            "https://www.pinterest.com/pin/999888777",
            "https://pinterest.co.uk/pin/999888777/",
        )
        repeat(threads) { i ->
            pool.execute {
                ready.countDown()
                start.await()
                if (registry.add("j$i", variants[i], config) == JobRegistry.AddResult.ADDED) {
                    added.incrementAndGet()
                }
            }
        }
        ready.await(5, TimeUnit.SECONDS)
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(1, added.get())
        assertEquals(1, registry.pendingCount())
    }
}

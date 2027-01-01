package com.pinsaver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

class HttpRetryTest {

    @Test
    fun `retryable statuses are 429 and 5xx only`() {
        assertTrue(HttpRetry.isRetryable(429))
        assertTrue(HttpRetry.isRetryable(500))
        assertTrue(HttpRetry.isRetryable(599))
        assertFalse(HttpRetry.isRetryable(403))
        assertFalse(HttpRetry.isRetryable(404))
        assertFalse(HttpRetry.isRetryable(400))
    }

    @Test
    fun `backoff grows exponentially and is capped`() {
        assertEquals(500L, HttpRetry.backoffDelayMs(0))
        assertEquals(1000L, HttpRetry.backoffDelayMs(1))
        assertEquals(2000L, HttpRetry.backoffDelayMs(2))
        assertEquals(HttpRetry.MAX_DELAY_MS, HttpRetry.backoffDelayMs(20))
    }

    @Test
    fun `parses Retry-After seconds and http date`() {
        assertEquals(3000L, HttpRetry.parseRetryAfterMs("3"))
        assertEquals(0L, HttpRetry.parseRetryAfterMs("0"))
        assertEquals(0L, HttpRetry.parseRetryAfterMs("-5"))
        // Дата в минулому → 0, не від'ємне значення.
        assertEquals(0L, HttpRetry.parseRetryAfterMs("Wed, 21 Oct 2015 07:28:00 GMT"))
        assertNull(HttpRetry.parseRetryAfterMs(null))
        assertNull(HttpRetry.parseRetryAfterMs("garbage"))
    }

    @Test
    fun `retries transient errors up to max attempts then throws`() {
        val attempts = AtomicInteger(0)
        val delays = mutableListOf<Long>()
        val retrier = HttpRetrier(maxAttempts = 3, sleeper = { delays.add(it) })
        try {
            retrier.run(
                attempt = {
                    attempts.incrementAndGet()
                    throw HttpStatusException(503, null, "HTTP 503")
                },
            )
            throw AssertionError("очікували HttpStatusException")
        } catch (e: HttpStatusException) {
            assertEquals(503, e.code)
        }
        assertEquals(3, attempts.get())
        assertEquals(listOf(500L, 1000L), delays)
    }

    @Test
    fun `succeeds after transient failures without exhausting attempts`() {
        val attempts = AtomicInteger(0)
        val delays = mutableListOf<Long>()
        val retrier = HttpRetrier(sleeper = { delays.add(it) })
        val result = retrier.run {
            if (attempts.incrementAndGet() < 3) throw SocketTimeoutException("timeout")
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(3, attempts.get())
        assertEquals(listOf(500L, 1000L), delays)
    }

    @Test
    fun `uses Retry-After delay when provided`() {
        val delays = mutableListOf<Long>()
        val retrier = HttpRetrier(sleeper = { delays.add(it) })
        val attempts = AtomicInteger(0)
        retrier.run {
            if (attempts.incrementAndGet() == 1) throw HttpStatusException(429, 2500L, "HTTP 429")
            "ok"
        }
        assertEquals(listOf(2500L), delays)
    }

    @Test
    fun `does not retry permanent errors`() {
        val attempts = AtomicInteger(0)
        val retrier = HttpRetrier(sleeper = {})
        try {
            retrier.run {
                attempts.incrementAndGet()
                throw HttpStatusException(404, null, "HTTP 404")
            }
            throw AssertionError("очікували HttpStatusException")
        } catch (e: HttpStatusException) {
            assertEquals(404, e.code)
        }
        assertEquals(1, attempts.get())
    }

    @Test
    fun `cancellation aborts before next attempt`() {
        val attempts = AtomicInteger(0)
        var cancelled = false
        val retrier = HttpRetrier(sleeper = { cancelled = true }, isCancelled = { cancelled })
        try {
            retrier.run {
                attempts.incrementAndGet()
                throw HttpStatusException(503, null, "HTTP 503")
            }
            throw AssertionError("очікували DownloadCancelledException")
        } catch (e: DownloadCancelledException) {
            // очікувано
        }
        assertEquals(1, attempts.get())
    }
}

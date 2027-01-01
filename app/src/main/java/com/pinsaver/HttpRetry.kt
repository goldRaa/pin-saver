package com.pinsaver

import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketException
import java.net.UnknownHostException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Скасування завантаження користувачем (не помилка). */
class DownloadCancelledException : IOException("Завантаження скасовано")

/** Невідновна помилка протоколу/даних — повторювати запит немає сенсу. */
class NonRetryableException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Неуспішний HTTP-статус із можливим Retry-After. */
class HttpStatusException(
    val code: Int,
    val retryAfterMs: Long?,
    message: String,
) : IOException(message)

/** Політика повторів для тимчасових мережевих збоїв (обмежена кількість спроб). */
object HttpRetry {
    const val MAX_ATTEMPTS = 4
    const val BASE_DELAY_MS = 500L
    const val MAX_DELAY_MS = 8_000L

    fun isRetryable(code: Int): Boolean = code == 429 || code in 500..599

    /** Retry-After у секундах або HTTP-даті; null, якщо заголовка немає/некоректний. */
    fun parseRetryAfterMs(value: String?, nowMillis: Long = System.currentTimeMillis()): Long? {
        if (value.isNullOrBlank()) return null
        val trimmed = value.trim()
        trimmed.toLongOrNull()?.let { return (it * 1000L).coerceAtLeast(0L) }
        return runCatching {
            val when0 = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
            (when0.toInstant().toEpochMilli() - nowMillis).coerceAtLeast(0L)
        }.getOrNull()
    }

    /** Експоненційний backoff: base, 2*base, 4*base… з обмеженням зверху. */
    fun backoffDelayMs(attempt: Int, baseMs: Long = BASE_DELAY_MS, maxMs: Long = MAX_DELAY_MS): Long {
        val shift = attempt.coerceIn(0, 10)
        return (baseMs shl shift).coerceAtMost(maxMs)
    }

    /** Чи варто повторювати саме цю помилку. Постійні (4xx, парсинг) — ні. */
    fun isRetryable(e: Throwable): Boolean = when (e) {
        is HttpStatusException -> isRetryable(e.code)
        is NonRetryableException, is DownloadCancelledException -> false
        is InterruptedIOException, is ConnectException, is SocketException,
        is UnknownHostException, is okio.EOFException -> true
        else -> false
    }

    fun retryAfterMs(e: Throwable): Long? = (e as? HttpStatusException)?.retryAfterMs
}

/**
 * Виконує блок із обмеженою кількістю повторів і паузою (backoff / Retry-After).
 * Поважає скасування: перед кожною спробою і після паузи перевіряє [isCancelled].
 */
class HttpRetrier(
    private val maxAttempts: Int = HttpRetry.MAX_ATTEMPTS,
    private val sleeper: (Long) -> Unit = { ms -> Thread.sleep(ms) },
    private val isCancelled: () -> Boolean = { false },
) {
    fun <T> run(
        retryAfterMs: (Throwable) -> Long? = HttpRetry::retryAfterMs,
        retryable: (Throwable) -> Boolean = HttpRetry::isRetryable,
        attempt: () -> T,
    ): T {
        var failures = 0
        while (true) {
            if (isCancelled()) throw DownloadCancelledException()
            try {
                return attempt()
            } catch (e: Throwable) {
                if (e is DownloadCancelledException) throw e
                if (isCancelled()) throw DownloadCancelledException()
                failures++
                if (failures >= maxAttempts || !retryable(e)) throw e
                val delay = (retryAfterMs(e) ?: HttpRetry.backoffDelayMs(failures - 1))
                    .coerceIn(0L, MAX_WAIT_MS)
                if (delay > 0) {
                    try {
                        sleeper(delay)
                    } catch (ie: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw DownloadCancelledException()
                    }
                }
                if (isCancelled()) throw DownloadCancelledException()
            }
        }
    }

    private companion object {
        /** Навіть якщо сервер просить довше — не тримаємо завдання годинами. */
        const val MAX_WAIT_MS = 30_000L
    }
}

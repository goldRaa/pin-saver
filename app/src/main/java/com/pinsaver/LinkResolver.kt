package com.pinsaver

import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Розкриває короткі посилання `pin.it/…` до повного `pinterest.com/pin/<id>/`.
 * Використовується і в UI (щоб дубль-детект працював для коротких лінків),
 * і в сервісі (якщо завдання стартувало напряму з коротким URL).
 *
 * Редіректи обробляються вручну: кожен `Location` перевіряється на належність
 * Pinterest/pin.it ДО запиту, тож сторонній редірект ніколи не відкривається.
 */
object LinkResolver {
    private const val MAX_HOPS = 5

    fun resolve(
        client: OkHttpClient,
        url: String,
        isCancelled: () -> Boolean = { false },
        isShort: (String) -> Boolean = PinLinkParser::isShortLink,
        isPinUrl: (String) -> Boolean = { PinLinkParser.pinIdFrom(it) != null },
        isAllowedHost: (String) -> Boolean = { candidate ->
            val host = runCatching { java.net.URI(candidate).host?.lowercase() }.getOrNull()
            host != null && (PinLinkParser.isPinterestHost(host) || host == "pin.it")
        },
    ): String {
        if (!isShort(url)) return url
        if (isCancelled()) throw DownloadCancelledException()
        // Авторедіректи вимкнено: інакше OkHttp сам пішов би на будь-який
        // сторонній хост із заголовка Location.
        val noRedirect = client.newBuilder().followRedirects(false).build()
        for (head in listOf(true, false)) {
            try {
                follow(noRedirect, url, head, isCancelled, isPinUrl, isAllowedHost)?.let { return it }
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (e: Exception) {
                if (isCancelled()) throw DownloadCancelledException()
                // Деякі сервери не люблять HEAD — пробуємо GET.
            }
            if (isCancelled()) throw DownloadCancelledException()
        }
        return url
    }

    private fun follow(
        client: OkHttpClient,
        start: String,
        head: Boolean,
        isCancelled: () -> Boolean,
        isPinUrl: (String) -> Boolean,
        isAllowedHost: (String) -> Boolean,
    ): String? {
        var current = start
        repeat(MAX_HOPS) {
            if (isCancelled()) throw DownloadCancelledException()
            val builder = Request.Builder().url(current).header("User-Agent", PinApi.USER_AGENT)
            val request = if (head) builder.head().build() else builder.build()
            client.newCall(request).execute().use { response ->
                val location = response.header("Location")
                if (response.isRedirect && !location.isNullOrBlank()) {
                    val next = response.request.url.resolve(location)?.toString() ?: return null
                    if (!isAllowedHost(next)) return null
                    if (isPinUrl(next)) return next
                    current = next
                } else {
                    val finalUrl = response.request.url.toString()
                    return if (isPinUrl(finalUrl)) finalUrl else null
                }
            }
        }
        return null
    }
}

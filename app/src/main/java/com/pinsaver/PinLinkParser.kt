package com.pinsaver

/**
 * Витягує Pinterest-посилання з тексту, який надсилає «Поділитися».
 *
 * Pinterest ділиться у вигляді «Заголовок https://…/pin/123/» або коротким
 * `pin.it/…`; у тексті можуть бути й інші URL, тож обираємо саме Pinterest.
 */
object PinLinkParser {
    private val urlRegex = Regex("""https?://[^\s"'<>]+""")
    private val pinIdRegex = Regex("""/pin/(?:[^/]*/)?(\d+)""")
    private val trailingDigitsRegex = Regex("""(\d{6,})""")

    /**
     * Точний перелік доменів Pinterest (com + регіональні ccTLD). Піддомени
     * (www, ru, m, api…) дозволені, але лише як суфікс «.домен»: `pinterest.com.evil`
     * або `pinterest.evil` не збігаються жодним записом і відхиляються.
     */
    private val allowedDomains = listOf(
        "pinterest.com",
        "pinterest.co.uk", "pinterest.ca", "pinterest.de", "pinterest.fr",
        "pinterest.es", "pinterest.it", "pinterest.com.au", "pinterest.at", "pinterest.ch",
        "pinterest.dk", "pinterest.ie", "pinterest.jp", "pinterest.com.mx", "pinterest.co.nz",
        "pinterest.pt", "pinterest.se", "pinterest.nl", "pinterest.be", "pinterest.no",
        "pinterest.pl", "pinterest.ru", "pinterest.com.br", "pinterest.com.tr", "pinterest.co.kr",
        "pinterest.co.za", "pinterest.cl", "pinterest.cz", "pinterest.fi", "pinterest.gr",
        "pinterest.hu", "pinterest.co.id", "pinterest.in", "pinterest.ph", "pinterest.com.tw",
        "pinterest.com.ar", "pinterest.co",
    )
    private const val SHORT_HOST = "pin.it"

    fun isPinterestHost(host: String): Boolean {
        val normalized = host.lowercase().trimEnd('.')
        if (normalized.isEmpty()) return false
        return allowedDomains.any { normalized == it || normalized.endsWith(".$it") }
    }

    /** Усі Pinterest-посилання з тексту (для пакетного збереження), порядок збережено. */
    fun findAllPinterestUrls(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        return urlRegex.findAll(text)
            .map { it.value.trimEnd('.', ',', ')', ']', ';', ':', '!', '?') }
            .filter { url ->
                val host = hostOf(url) ?: return@filter false
                isPinterestHost(host) || host == SHORT_HOST
            }
            .distinct()
            .toList()
    }

    /** Повертає перше Pinterest-посилання з тексту (або null). */
    fun findPinterestUrl(text: String?): String? = findAllPinterestUrls(text).firstOrNull()

    /** Ідентифікатор піна з повного посилання Pinterest; null для коротких/сторонніх URL. */
    fun pinIdFrom(url: String): String? {
        val uri = try {
            java.net.URI(url)
        } catch (e: Exception) {
            return null
        }
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
        if (!isPinterestHost(host)) return null
        val path = uri.path ?: return null
        pinIdRegex.find(path)?.groupValues?.get(1)?.let { return it }
        // Форма зі slug: …/pin/some-title--2885187256207927/
        if (path.startsWith("/pin/")) {
            return trailingDigitsRegex.findAll(path).lastOrNull()?.groupValues?.get(1)
        }
        return null
    }

    fun isShortLink(url: String): Boolean = hostOf(url) == SHORT_HOST

    /** Прибирає tracking-параметри, лишає чисте посилання на пін. */
    fun canonicalPinUrl(id: String): String = "https://www.pinterest.com/pin/$id/"

    private fun hostOf(url: String): String? = try {
        java.net.URI(url).host?.lowercase()?.trimEnd('.')
    } catch (e: Exception) {
        null
    }
}

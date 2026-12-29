package com.pinsaver

/**
 * Витягує Pinterest-посилання з тексту, який надсилає «Поділитися».
 *
 * Pinterest ділиться у вигляді «Заголовок https://…/pin/123/» або коротким
 * `pin.it/…`; у тексті можуть бути й інші URL, тож обираємо саме Pinterest.
 */
object PinLinkParser {
    private val urlRegex = Regex("""https?://[^\s"'<>]+""")
    private val pinHostRegex = Regex("""(?i)^(?:[a-z0-9-]+\.)*pinterest\.[a-z.]+$""")
    private val shortHostRegex = Regex("""(?i)^pin\.it$""")
    private val pinIdRegex = Regex("""/pin/(?:[^/]*/)?(\d+)""")
    private val trailingDigitsRegex = Regex("""(\d{6,})""")

    /** Повертає перше Pinterest-посилання з тексту (або null). */
    fun findPinterestUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        return urlRegex.findAll(text)
            .map { it.value.trimEnd('.', ',', ')', ']', ';', ':', '!', '?') }
            .firstOrNull { url ->
                val host = hostOf(url) ?: return@firstOrNull false
                pinHostRegex.matches(host) || shortHostRegex.matches(host)
            }
    }

    /** Ідентифікатор піна з повного посилання; null, якщо це коротке посилання. */
    fun pinIdFrom(url: String): String? {
        val path = try {
            java.net.URI(url).path ?: return null
        } catch (e: Exception) {
            return null
        }
        pinIdRegex.find(path)?.groupValues?.get(1)?.let { return it }
        // Форма зі slug: …/pin/some-title--2885187256207927/
        return trailingDigitsRegex.findAll(path).lastOrNull()?.groupValues?.get(1)
    }

    fun isShortLink(url: String): Boolean = shortHostRegex.matches(hostOf(url) ?: "")

    /** Прибирає tracking-параметри, лишає чисте посилання на пін. */
    fun canonicalPinUrl(id: String): String = "https://www.pinterest.com/pin/$id/"

    private fun hostOf(url: String): String? = try {
        java.net.URI(url).host?.lowercase()
    } catch (e: Exception) {
        null
    }
}

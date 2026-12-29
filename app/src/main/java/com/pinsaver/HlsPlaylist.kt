package com.pinsaver

/**
 * Мінімальний розбір HLS (m3u8): master-плейлист з варіантами якості
 * та медіа-плейлист із `EXT-X-MAP` (init-сегмент) і BYTERANGE-сегментами.
 */
object HlsPlaylist {

    data class Variant(val url: String, val bandwidth: Long, val height: Int)

    /** `length < 0` означає «весь ресурс за цим URI». */
    data class Range(val uri: String, val offset: Long, val length: Long)

    data class Media(
        val init: Range?,
        val segments: List<Range>,
        val durationSeconds: Double,
    )

    private val attrRegex = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")

    fun parseMaster(text: String, baseUrl: String): List<Variant> {
        val variants = mutableListOf<Variant>()
        var bandwidth = 0L
        var height = 0
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    val attrs = attributes(line.substringAfter(':'))
                    bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
                    height = Regex("""(\d+)""")
                        .find(attrs["RESOLUTION"].orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 0
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    variants += Variant(resolve(baseUrl, line), bandwidth, height)
                    bandwidth = 0L
                    height = 0
                }
            }
        }
        return variants
    }

    /** Аудіо-дорожки master-плейлиста (`EXT-X-MEDIA:TYPE=AUDIO`). */
    fun parseAudioRenditions(text: String, baseUrl: String): List<String> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") }
            .mapNotNull { attributes(it.substringAfter(':')).get("URI")?.trim('"') }
            .map { resolve(baseUrl, it) }
            .toList()

    fun parseMedia(text: String, baseUrl: String): Media {
        var init: Range? = null
        val segments = mutableListOf<Range>()
        var duration = 0.0

        // BYTERANGE може опускати offset: тоді продовження попереднього сегмента того ж URI.
        var pendingLength: Long? = null
        var pendingOffset: Long? = null
        var lastUri: String? = null
        var lastEnd = 0L

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = attributes(line.substringAfter(':'))
                    val uri = attrs["URI"]?.trim('"') ?: continue
                    val (length, offset) = parseByteRange(attrs["BYTERANGE"])
                    init = Range(resolve(baseUrl, uri), offset, length)
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val value = line.substringAfter(':')
                    pendingLength = value.substringBefore('@').toLongOrNull()
                    pendingOffset = value.substringAfter('@', "").toLongOrNull()
                }
                line.startsWith("#EXTINF:") -> {
                    duration += line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val uri = resolve(baseUrl, line)
                    val length = pendingLength
                    if (length == null) {
                        segments += Range(uri, 0, -1)
                        lastUri = uri
                        lastEnd = 0
                    } else {
                        val offset = pendingOffset
                            ?: if (lastUri == uri) lastEnd else 0L
                        segments += Range(uri, offset, length)
                        lastUri = uri
                        lastEnd = offset + length
                    }
                    pendingLength = null
                    pendingOffset = null
                }
            }
        }
        return Media(init, segments, duration)
    }

    private fun attributes(text: String): Map<String, String> =
        attrRegex.findAll(text).associate { m ->
            m.groupValues[1] to m.groupValues[2].trim('"')
        }

    private fun parseByteRange(value: String?): Pair<Long, Long> {
        if (value.isNullOrBlank()) return 0L to 0L
        return (value.substringBefore('@').toLongOrNull() ?: 0L) to
            (value.substringAfter('@', "").toLongOrNull() ?: 0L)
    }

    fun resolve(base: String, uri: String): String {
        if (uri.startsWith("http://") || uri.startsWith("https://")) return uri
        if (uri.startsWith("/")) {
            val origin = Regex("""^(https?://[^/]+)""").find(base)?.value ?: return uri
            return origin + uri
        }
        return base.substringBeforeLast('/') + "/" + uri
    }
}

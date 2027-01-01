package com.pinsaver

/**
 * Мінімальний розбір HLS (m3u8): master-плейлист з варіантами якості
 * та медіа-плейлист із `EXT-X-MAP` (init-сегмент) і BYTERANGE-сегментами.
 */
object HlsPlaylist {

    data class Variant(
        val url: String,
        val bandwidth: Long,
        val qualityDimension: Int,
        val audioGroup: String?,
        val hasAudioCodec: Boolean,
    )

    data class AudioRendition(
        val groupId: String,
        val url: String,
        val isDefault: Boolean,
        val autoSelect: Boolean,
    )

    /** `length < 0` означає «весь ресурс за цим URI». */
    data class Range(val uri: String, val offset: Long, val length: Long)

    data class Media(
        val init: Range?,
        val segments: List<Range>,
        val durationSeconds: Double,
        /** `#EXT-X-KEY:METHOD=…` відмінний від NONE → контент зашифрований. */
        val encrypted: Boolean = false,
        /** Чи був `#EXT-X-ENDLIST` (VOD-плейлист завершений). */
        val endList: Boolean = false,
    )

    private val attrRegex = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")

    fun parseMaster(text: String, baseUrl: String): List<Variant> {
        val variants = mutableListOf<Variant>()
        var bandwidth = 0L
        var qualityDimension = 0
        var audioGroup: String? = null
        var hasAudioCodec = false
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    val attrs = attributes(line.substringAfter(':'))
                    bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
                    val dimensions = attrs["RESOLUTION"]?.split('x')
                        ?.mapNotNull { it.toIntOrNull() }.orEmpty()
                    qualityDimension = dimensions.minOrNull() ?: 0
                    audioGroup = attrs["AUDIO"]
                    hasAudioCodec = attrs["CODECS"]?.contains("mp4a", ignoreCase = true) == true
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    variants += Variant(resolve(baseUrl, line), bandwidth, qualityDimension, audioGroup, hasAudioCodec)
                    bandwidth = 0L
                    qualityDimension = 0
                    audioGroup = null
                    hasAudioCodec = false
                }
            }
        }
        return variants
    }

    /** Аудіо-доріжки master-плейлиста, згруповані за EXT-X-MEDIA GROUP-ID. */
    fun parseAudioRenditions(text: String, baseUrl: String): List<AudioRendition> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("#EXT-X-MEDIA:") }
            .mapNotNull { line ->
                val attrs = attributes(line.substringAfter(':'))
                if (attrs["TYPE"] != "AUDIO") return@mapNotNull null
                val uri = attrs["URI"] ?: return@mapNotNull null
                val group = attrs["GROUP-ID"] ?: return@mapNotNull null
                AudioRendition(
                    groupId = group,
                    url = resolve(baseUrl, uri),
                    isDefault = attrs["DEFAULT"] == "YES",
                    autoSelect = attrs["AUTOSELECT"] == "YES",
                )
            }
            .toList()

    fun parseMedia(text: String, baseUrl: String): Media {
        var init: Range? = null
        val segments = mutableListOf<Range>()
        var duration = 0.0
        var pendingLength: Long? = null
        var pendingOffset: Long? = null
        var lastUri: String? = null
        var lastEnd = 0L
        var encrypted = false
        var endList = false

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = attributes(line.substringAfter(':'))
                    val uri = attrs["URI"]?.trim('"')?.takeIf { it.isNotBlank() } ?: continue
                    // Підтримуємо один init-сегмент: перший MAP фіксуємось, повторні ігноруємо.
                    if (init == null) {
                        val byteRange = attrs["BYTERANGE"]
                        init = if (byteRange.isNullOrBlank()) {
                            // EXT-X-MAP без BYTERANGE — весь ресурс за URI.
                            Range(resolve(baseUrl, uri), 0, -1)
                        } else {
                            Range(
                                resolve(baseUrl, uri),
                                byteRange.substringAfter('@', "").toLongOrNull() ?: 0L,
                                byteRange.substringBefore('@').toLongOrNull() ?: -1L,
                            )
                        }
                    }
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val method = attributes(line.substringAfter(':'))["METHOD"]
                    if (!method.isNullOrBlank() && !method.equals("NONE", ignoreCase = true)) {
                        encrypted = true
                    }
                }
                line == "#EXT-X-ENDLIST" -> endList = true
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
                        val offset = pendingOffset ?: if (lastUri == uri) lastEnd else 0L
                        segments += Range(uri, offset, length)
                        lastUri = uri
                        lastEnd = offset + length
                    }
                    pendingLength = null
                    pendingOffset = null
                }
            }
        }
        return Media(init, segments, duration, encrypted, endList)
    }

    /**
     * Сумарний розмір медіа в байтах, якщо він відомий точно (усі сегменти мають
     * BYTERANGE). Якщо бодай один сегмент без BYTERANGE — null: точний відсоток
     * завантаження обчислити неможливо.
     */
    fun expectedBytes(media: Media): Long? {
        var total = 0L
        media.init?.let {
            if (it.length < 0) return null
            total += it.length
        }
        for (segment in media.segments) {
            if (segment.length < 0) return null
            total += segment.length
        }
        return total
    }

    private fun attributes(text: String): Map<String, String> =
        attrRegex.findAll(text).associate { m ->
            m.groupValues[1] to m.groupValues[2].trim('"')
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

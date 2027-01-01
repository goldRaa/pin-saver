package com.pinsaver

import okhttp3.OkHttpClient

/** Канонічна ідентичність піна: стабільний Pinterest Pin ID + канонічний URL. */
data class ResolvedPin(val pinId: String, val canonicalUrl: String)

/**
 * Результат розбору пакета посилань: унікальні за Pin ID цілі (порядок
 * збережено) та відхилені некоректні посилання. Один поганий елемент не
 * зупиняє решту.
 */
data class BatchPlan(
    val targets: List<ResolvedPin>,
    val invalid: List<String>,
    val duplicates: Int,
)

/**
 * Спільна валідація/нормалізація посилань для одиночних і пакетних завдань
 * (використовується і UI, і сервісом).
 */
object DownloadPipeline {

    /**
     * Приймає повне Pinterest-посилання (будь-який регіональний/мобільний домен,
     * tracking-параметри) або коротке `pin.it/…` (розкривається [resolveShort]).
     * Повертає стабільний Pin ID та канонічний URL; кидає [NonRetryableException]
     * для некоректних/сторонніх посилань і [DownloadCancelledException] при скасуванні.
     */
    fun resolvePin(
        client: OkHttpClient,
        url: String,
        isCancelled: () -> Boolean = { false },
        resolveShort: (String) -> String = { link ->
            LinkResolver.resolve(client, link, isCancelled)
        },
    ): ResolvedPin {
        if (isCancelled()) throw DownloadCancelledException()
        val direct = PinLinkParser.pinIdFrom(url)
        if (direct != null) {
            return ResolvedPin(direct, PinLinkParser.canonicalPinUrl(direct))
        }
        if (!PinLinkParser.isShortLink(url)) {
            throw NonRetryableException("некоректне посилання Pinterest")
        }
        val resolved = resolveShort(url)
        if (isCancelled()) throw DownloadCancelledException()
        val pinId = PinLinkParser.pinIdFrom(resolved)
            ?: throw NonRetryableException("не вдалося розпізнати пін із короткого посилання")
        return ResolvedPin(pinId, PinLinkParser.canonicalPinUrl(pinId))
    }

    /**
     * Пакетний розбір: кожне посилання обробляється незалежно, дублікати за
     * Pin ID (навіть у різних формах URL) згортаються в один, некоректні —
     * у [BatchPlan.invalid]. Скасування перериває весь розбір.
     */
    fun planBatch(
        urls: List<String>,
        resolve: (String) -> ResolvedPin,
    ): BatchPlan {
        val targets = LinkedHashMap<String, ResolvedPin>()
        val invalid = mutableListOf<String>()
        var duplicates = 0
        for (url in urls) {
            val pin = try {
                resolve(url)
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (e: Exception) {
                // Один некоректний/недоступний елемент не зупиняє решту пакета.
                invalid += url
                continue
            }
            if (targets.containsKey(pin.pinId)) {
                duplicates++
            } else {
                targets[pin.pinId] = pin
            }
        }
        return BatchPlan(targets.values.toList(), invalid, duplicates)
    }

    fun planBatch(
        client: OkHttpClient,
        urls: List<String>,
        isCancelled: () -> Boolean = { false },
        resolveShort: (String) -> String = { link ->
            LinkResolver.resolve(client, link, isCancelled)
        },
    ): BatchPlan = planBatch(urls) { url -> resolvePin(client, url, isCancelled, resolveShort) }
}

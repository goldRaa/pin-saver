package com.pinsaver

/**
 * Політика мережі для налаштування «Лише нелімітна мережа (Wi-Fi)».
 *
 * Семантика — саме UNMETERED (`NET_CAPABILITY_NOT_METERED`), а не «тільки Wi-Fi»:
 * Wi-Fi, Ethernet та інші нелімітні мережі дозволені, мобільна (metered) — ні.
 * Відсутність активної мережі — завантаження не стартує.
 */
object NetworkPolicy {
    fun allowsDownload(
        unmeteredOnly: Boolean,
        hasActiveNetwork: Boolean,
        isUnmetered: Boolean,
    ): Boolean {
        if (!unmeteredOnly) return true
        return hasActiveNetwork && isUnmetered
    }
}

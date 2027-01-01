package com.pinsaver

import java.io.File

/**
 * Керування тимчасовими директоріями завантажень у cacheDir (`download-*`).
 * Ніколи не видаляє активні директорії: або явно переданий список [exclude],
 * або свіжі (за [maxAgeMs]) вважаються активними.
 */
object TempFiles {
    const val DOWNLOAD_PREFIX = "download-"
    const val STALE_AGE_MS = 60 * 60 * 1000L

    fun downloadDirs(cacheDir: File): List<File> =
        cacheDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith(DOWNLOAD_PREFIX) }
            .orEmpty()

    fun sizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { if (it.isFile) total += it.length() }
        return total
    }

    /** Скільки місця займають тимчасові директорії завантажень. */
    fun totalSizeBytes(cacheDir: File): Long = downloadDirs(cacheDir).sumOf { sizeBytes(it) }

    /** Видаляє застарілі `download-*` директорії; повертає кількість видалених. */
    fun cleanupStale(
        cacheDir: File,
        maxAgeMs: Long = STALE_AGE_MS,
        exclude: Set<File> = emptySet(),
        now: Long = System.currentTimeMillis(),
    ): Int {
        var removed = 0
        for (dir in downloadDirs(cacheDir)) {
            if (dir in exclude) continue
            val age = now - lastModifiedDeep(dir)
            if (age >= maxAgeMs && dir.deleteRecursively()) removed++
        }
        return removed
    }

    /** Найновіший mtime серед директорії та її вмісту (активне завантаження пише файли). */
    fun lastModifiedDeep(dir: File): Long =
        dir.walkTopDown().filter { it.exists() }.maxOfOrNull { it.lastModified() } ?: 0L
}

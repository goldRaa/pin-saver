package com.pinsaver

import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Керування тимчасовими директоріями завантажень у cacheDir (`download-*`).
 *
 * Активні робочі директорії реєструються в процесному реєстрі [activeDirs]
 * через [createWorkDir] і знімаються через [releaseWorkDir]. [cleanupStale]
 * НІКОЛИ не видаляє зареєстровані директорії, незалежно від того, хто його
 * викликає (сервіс, екран налаштувань) і наскільки «старий» їх timestamp.
 * Після загибелі процесу реєстр порожній — startup-cleanup прибирає залишки.
 */
object TempFiles {
    const val DOWNLOAD_PREFIX = "download-"
    const val STALE_AGE_MS = 60 * 60 * 1000L

    private val lock = Any()
    private val activeDirs = HashSet<String>()

    private fun key(dir: File): String =
        runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)

    /** Створює унікальну робочу директорію й одразу реєструє її як активну. */
    fun createWorkDir(cacheDir: File): File = synchronized(lock) {
        val dir = File(cacheDir, "$DOWNLOAD_PREFIX${UUID.randomUUID()}")
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("не вдалося створити тимчасову директорію ${dir.absolutePath}")
        }
        activeDirs.add(key(dir))
        dir
    }

    fun isActive(dir: File): Boolean = synchronized(lock) { key(dir) in activeDirs }

    /** Знімає реєстрацію й видаляє директорію (ідемпотентно). */
    fun releaseWorkDir(dir: File) {
        synchronized(lock) {
            activeDirs.remove(key(dir))
            runCatching { dir.deleteRecursively() }
        }
    }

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

    /**
     * Видаляє застарілі `download-*` директорії; повертає кількість видалених.
     * Активні (зареєстровані) та передані в [exclude] пропускаються завжди.
     */
    fun cleanupStale(
        cacheDir: File,
        maxAgeMs: Long = STALE_AGE_MS,
        exclude: Set<File> = emptySet(),
        now: Long = System.currentTimeMillis(),
    ): Int = synchronized(lock) {
        val excludeKeys = exclude.map { key(it) }.toSet()
        var removed = 0
        for (dir in downloadDirs(cacheDir)) {
            val k = key(dir)
            if (k in activeDirs || k in excludeKeys) continue
            val age = now - lastModifiedDeep(dir)
            if (age >= maxAgeMs && dir.deleteRecursively()) removed++
        }
        removed
    }

    /** Найновіший mtime серед директорії та її вмісту (активне завантаження пише файли). */
    fun lastModifiedDeep(dir: File): Long =
        dir.walkTopDown().filter { it.exists() }.maxOfOrNull { it.lastModified() } ?: 0L
}

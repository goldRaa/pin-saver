package com.pinsaver

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TempFilesTest {

    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("pinsaver-cache-test").toFile()
    }

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    private fun makeDir(name: String, ageMs: Long, payload: ByteArray = ByteArray(10)): File {
        val dir = File(cacheDir, name).apply { mkdirs() }
        val file = File(dir, "part.bin").apply { writeBytes(payload) }
        val time = System.currentTimeMillis() - ageMs
        file.setLastModified(time)
        dir.setLastModified(time)
        return dir
    }

    @Test
    fun `only download prefixed dirs are managed`() {
        val download = makeDir("download-1", 0)
        makeDir("other-dir", 0)
        assertEquals(listOf(download), TempFiles.downloadDirs(cacheDir))
    }

    @Test
    fun `cleanup removes stale dirs but keeps fresh and excluded ones`() {
        val stale = makeDir("download-stale", 2 * 60 * 60 * 1000L, ByteArray(100))
        val fresh = makeDir("download-fresh", 1000L)
        val excludedStale = makeDir("download-excluded", 2 * 60 * 60 * 1000L)
        val removed = TempFiles.cleanupStale(
            cacheDir,
            maxAgeMs = 60 * 60 * 1000L,
            exclude = setOf(excludedStale),
        )
        assertEquals(1, removed)
        assertFalse(stale.exists())
        assertTrue(fresh.exists())
        assertTrue(excludedStale.exists())
    }

    @Test
    fun `size accounts for nested files`() {
        val dir = File(cacheDir, "download-x").apply { mkdirs() }
        File(dir, "a.bin").writeBytes(ByteArray(1000))
        File(dir, "sub").mkdirs()
        File(dir, "sub/b.bin").writeBytes(ByteArray(500))
        assertEquals(1500L, TempFiles.totalSizeBytes(cacheDir))
    }

    @Test
    fun `cleanup with zero age removes every non-excluded dir`() {
        val a = makeDir("download-a", 0)
        val b = makeDir("download-b", 0)
        val removed = TempFiles.cleanupStale(cacheDir, maxAgeMs = 0L, exclude = setOf(b))
        assertEquals(1, removed)
        assertFalse(a.exists())
        assertTrue(b.exists())
    }

    private fun makeOld(dir: File) {
        val time = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
        dir.walkTopDown().forEach { it.setLastModified(time) }
    }

    @Test
    fun `active work dir is never deleted by cleanup even with zero age`() {
        val active = TempFiles.createWorkDir(cacheDir)
        File(active, "part.bin").writeBytes(ByteArray(10))
        makeOld(active)
        assertTrue(TempFiles.isActive(active))

        val stale = makeDir("download-stale", 2 * 60 * 60 * 1000L)
        val removed = TempFiles.cleanupStale(cacheDir, maxAgeMs = 0L)

        assertEquals(1, removed)
        assertTrue("активна директорія захищена попри старий mtime", active.exists())
        assertFalse(stale.exists())
    }

    @Test
    fun `settings style cleanup keeps active stale dir and removes crashed leftovers`() {
        val active = TempFiles.createWorkDir(cacheDir)
        File(active, "part.bin").writeBytes(ByteArray(10))
        makeOld(active)
        // Наслідок падіння процесу: директорія не зареєстрована, але свіжа.
        val crashed = makeDir("download-crashed", 0)

        // Екран налаштувань викликає cleanupStale зі стандартним віком (1 год).
        assertEquals(0, TempFiles.cleanupStale(cacheDir))
        assertTrue(active.exists())
        assertTrue("свіжа осиротіла директорія не видаляється за віком", crashed.exists())

        // Startup-прибирання після перезапуску процесу прибирає все незареєстроване.
        TempFiles.releaseWorkDir(active)
        assertEquals(1, TempFiles.cleanupStale(cacheDir, maxAgeMs = 0L))
        assertFalse(active.exists())
        assertFalse(crashed.exists())
    }

    @Test
    fun `released work dir is unregistered and removed immediately`() {
        val dir = TempFiles.createWorkDir(cacheDir)
        File(dir, "x.bin").writeBytes(ByteArray(5))
        assertTrue(dir.exists())
        TempFiles.releaseWorkDir(dir)
        assertFalse(dir.exists())
        assertFalse(TempFiles.isActive(dir))
        assertEquals(0L, TempFiles.totalSizeBytes(cacheDir))
    }

    @Test
    fun `concurrent cleanup and finish never throws and leaves no active dirs`() {
        val dirs = (1..8).map { TempFiles.createWorkDir(cacheDir) }
        dirs.forEach { dir ->
            File(dir, "part.bin").writeBytes(ByteArray(10))
            makeOld(dir)
        }
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val cleaner = Thread {
            repeat(200) {
                runCatching { TempFiles.cleanupStale(cacheDir, maxAgeMs = 0L) }
                    .onFailure { errors += it }
            }
        }
        cleaner.start()
        // Поки cleaner крутиться, завершуємо завдання одне за одним.
        dirs.forEach { TempFiles.releaseWorkDir(it) }
        cleaner.join(10_000)
        assertTrue(errors.toString(), errors.isEmpty())
        dirs.forEach { assertFalse(it.exists()) }
        assertEquals(0L, TempFiles.totalSizeBytes(cacheDir))
    }
}

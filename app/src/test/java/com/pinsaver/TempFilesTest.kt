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
}

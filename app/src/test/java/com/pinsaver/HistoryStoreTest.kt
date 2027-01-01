package com.pinsaver

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class HistoryStoreTest {

    private lateinit var context: Context
    private lateinit var store: HistoryStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("pinsaver_history", Context.MODE_PRIVATE).edit().clear().commit()
        store = HistoryStore(context)
    }

    private fun entry(
        pinId: String,
        time: Long = 1000L,
        title: String = "Відео $pinId",
    ) = HistoryEntry(
        pinId = pinId,
        title = title,
        fileName = "$pinId.mp4",
        uri = "content://media/video/$pinId",
        timeMillis = time,
        mode = SaveMode.VIDEO_WITH_AUDIO,
        sizeBytes = 123456,
    )

    private fun rawPrefs() = context.getSharedPreferences("pinsaver_history", Context.MODE_PRIVATE)

    @Test
    fun `empty history`() {
        assertEquals(emptyList<HistoryEntry>(), store.all())
        assertNull(store.find("123"))
    }

    @Test
    fun `add and find by pin id`() {
        store.add(entry("111"))
        store.add(entry("222"))
        assertEquals("222", store.find("222")?.pinId)
        assertEquals(listOf("222", "111"), store.all().map { it.pinId })
    }

    @Test
    fun `re-download updates the same entry instead of duplicating`() {
        store.add(entry("111", time = 1000L))
        store.add(entry("111", time = 2000L, title = "Нова назва"))
        val all = store.all()
        assertEquals(1, all.size)
        assertEquals("Нова назва", all[0].title)
        assertEquals(2000L, all[0].timeMillis)
    }

    @Test
    fun `remove deletes single entry`() {
        store.add(entry("111"))
        store.add(entry("222"))
        store.remove("111")
        assertNull(store.find("111"))
        assertEquals(1, store.all().size)
    }

    @Test
    fun `clear empties history`() {
        store.add(entry("111"))
        store.add(entry("222"))
        store.clear()
        assertEquals(emptyList<HistoryEntry>(), store.all())
    }

    @Test
    fun `all entries round-trip through json`() {
        val original = entry("333", time = 5000L, title = "Quote \" and \\ chars")
        store.add(original)
        val loaded = store.find("333")
        assertEquals(original, loaded)
    }

    @Test
    fun `new metadata fields round-trip and mode is stored by name`() {
        val original = entry("444").copy(
            mode = SaveMode.VIDEO_ONLY,
            durationMs = 15000L,
            width = 720,
            height = 1280,
            sourceUrl = "https://www.pinterest.com/pin/444/",
        )
        store.add(original)
        assertEquals(original, store.find("444"))
        val raw = rawPrefs().getString("entries_v2", null)!!
        assertTrue(raw.contains("\"mode\":\"VIDEO_ONLY\""))
        assertTrue(raw.contains("\"version\":2"))
    }

    @Test
    fun `one corrupted record does not destroy other entries`() {
        val raw = """
            {"version":2,"entries":[
              {"pinId":"1","title":"ok","fileName":"a.mp4","uri":"content://a","time":100,"mode":"VIDEO_ONLY","size":10},
              "not an object",
              {"pinId":"broken-without-uri"},
              {"pinId":"2","title":"also ok","fileName":"b.mp4","uri":"content://b","time":200,"mode":"AUDIO_ONLY","size":20}
            ]}
        """.trimIndent()
        rawPrefs().edit().putString("entries_v2", raw).commit()
        val all = store.all()
        assertEquals(listOf("2", "1"), all.map { it.pinId })
        assertEquals(SaveMode.AUDIO_ONLY, all[0].mode)
        assertEquals(SaveMode.VIDEO_ONLY, all[1].mode)
    }

    @Test
    fun `legacy array format with ordinal mode is still readable`() {
        val legacy = """
            [{"pinId":"9","title":"Старе","fileName":"f.mp4","uri":"content://old/9","time":777,"mode":2,"size":555}]
        """.trimIndent()
        rawPrefs().edit().putString("entries", legacy).commit()
        val loaded = store.find("9")!!
        assertEquals(SaveMode.AUDIO_ONLY, loaded.mode)
        assertEquals(555L, loaded.sizeBytes)
        assertEquals("Старе", loaded.title)
    }

    @Test
    fun `legacy data migrates to versioned format on next write`() {
        val legacy = """[{"pinId":"9","uri":"content://old/9","time":1,"mode":1,"size":5}]"""
        rawPrefs().edit().putString("entries", legacy).commit()
        store.add(entry("10"))
        assertNull(rawPrefs().getString("entries", null))
        assertTrue(rawPrefs().getString("entries_v2", null)!!.contains("\"version\":2"))
        assertEquals(setOf("9", "10"), store.all().map { it.pinId }.toSet())
    }

    @Test
    fun `completely broken json yields empty history instead of crash`() {
        rawPrefs().edit().putString("entries_v2", "{not json").commit()
        rawPrefs().edit().putString("entries", "[broken").commit()
        assertEquals(emptyList<HistoryEntry>(), store.all())
    }

    @Test
    fun `stale entry for deleted file is removed and does not block re-download`() {
        store.add(entry("555"))
        assertNull(store.findDownloaded("555") { false })
        assertNull(store.find("555"))
        // Після цього той самий пін можна знову додати як новий запис.
        store.add(entry("555", time = 9000L))
        assertEquals(9000L, store.find("555")!!.timeMillis)
    }

    @Test
    fun `live entry is returned by findDownloaded`() {
        store.add(entry("666"))
        assertEquals("666", store.findDownloaded("666") { true }?.pinId)
    }

    @Test
    fun `security exception in availability check is treated as unavailable`() {
        store.add(entry("777"))
        val result = store.findDownloaded("777") { throw SecurityException("revoked") }
        assertNull(result)
        assertNull(store.find("777"))
    }

    @Test
    fun `short url duplicate detection works after resolution via pin id`() {
        // Історія містить запис, завантажений за канонічним URL.
        store.add(entry("673921531790235363"))
        // Після резолву короткого pin.it -> /pin/<id> отримуємо той самий id.
        val resolved = "https://www.pinterest.com/pin/673921531790235363/"
        val pinId = PinLinkParser.pinIdFrom(resolved)
        assertEquals("673921531790235363", pinId)
        val found = store.findDownloaded(pinId!!) { true }
        assertEquals("673921531790235363", found?.pinId)
    }

    @Test
    fun `saved files availability and deletion for local file uri`() {
        val file = Files.createTempFile("pinsaver-saved", ".mp4").toFile()
        try {
            file.writeBytes(ByteArray(10))
            val uri = android.net.Uri.fromFile(file).toString()
            assertTrue(SavedFiles.isAvailable(context, uri))
            assertTrue(SavedFiles.delete(context, uri))
            assertFalse(file.exists())
            assertFalse(SavedFiles.isAvailable(context, uri))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `missing or malformed uri is unavailable and not deleted`() {
        assertFalse(SavedFiles.isAvailable(context, "not a uri"))
        assertFalse(SavedFiles.isAvailable(context, "file:///definitely/not/here.mp4"))
        assertFalse(SavedFiles.delete(context, "content://media/video/does-not-exist"))
    }
}

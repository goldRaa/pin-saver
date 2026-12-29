package com.pinsaver

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class HistoryStoreTest {

    private lateinit var store: HistoryStore

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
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
}

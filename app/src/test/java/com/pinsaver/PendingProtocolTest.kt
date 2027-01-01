package com.pinsaver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Протокол публікації файла: прихований запис → запис → закриття → розмір →
 * перевірка цілісності → commit-точка → видимий файл. Тут перевіряється
 * [PendingPublisher] (та сама логіка, що використовує MediaStoreSaver);
 * реальний ContentResolver/MediaStore на JVM не запускається.
 */
class PendingProtocolTest {

    private val inspection = MediaInspection(
        hasVideo = true,
        hasAudio = true,
        videoReadable = true,
        audioReadable = true,
        durationUs = 1000L,
        width = 720,
        height = 1280,
    )

    private inner class FakeStore(
        private val reportedSize: Long? = 100L,
        private val makeVisibleResult: Boolean = true,
    ) {
        val events = mutableListOf<String>()
        var visible = false
        var deleted = false
        var wroteBytes = 0

        val publisher = PendingPublisher(
            pendingSupported = true,
            insert = { pending ->
                events += "insert(pending=$pending)"
                "entry-1"
            },
            openOutput = { id ->
                events += "open($id)"
                object : ByteArrayOutputStream() {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        super.write(b, off, len)
                        wroteBytes += len
                    }

                    override fun close() {
                        super.close()
                        events += "close"
                    }
                }
            },
            querySize = {
                events += "querySize"
                reportedSize
            },
            validate = {
                events += "validate"
                inspection
            },
            makeVisible = {
                events += "makeVisible"
                if (makeVisibleResult) visible = true
                makeVisibleResult
            },
            delete = {
                events += "delete"
                deleted = true
            },
        )
    }

    private fun inspectionForTests() = inspection

    @Test
    fun `successful save follows hidden write close size validate order`() {
        val store = FakeStore(reportedSize = 4L)
        val published = store.publisher.save(isCancelled = { false }) { out: OutputStream ->
            out.write(byteArrayOf(1, 2, 3, 4))
            4L
        }
        assertEquals(
            listOf("insert(pending=true)", "open(entry-1)", "close", "querySize", "validate"),
            store.events,
        )
        assertFalse("файл невидимий до publish", store.visible)
        assertEquals(4L, published.sizeBytes)
        assertEquals(inspectionForTests(), published.inspection)

        assertTrue(published.publish())
        assertTrue(store.visible)
        assertEquals("makeVisible", store.events.last())

        // Повторний publish і discard після публікації — no-op.
        val eventsAfterPublish = store.events.size
        assertTrue(published.publish())
        published.discard()
        assertEquals(eventsAfterPublish, store.events.size)
        assertFalse(store.deleted)
    }

    @Test
    fun `write failure deletes hidden entry and never publishes`() {
        val store = FakeStore()
        assertThrows(IOException::class.java) {
            store.publisher.save(isCancelled = { false }) { throw IOException("disk full") }
        }
        assertTrue(store.deleted)
        assertFalse(store.visible)
        assertFalse("makeVisible" in store.events)
        assertTrue("close" in store.events)
    }

    @Test
    fun `validation failure deletes hidden entry and never publishes`() {
        val store = FakeStore()
        val publisher = PendingPublisher(
            pendingSupported = true,
            insert = { store.events += "insert"; "entry-1" },
            openOutput = { object : ByteArrayOutputStream() {} },
            querySize = { 10L },
            validate = {
                store.events += "validate"
                throw IOException("не MP4")
            },
            makeVisible = { store.events += "makeVisible"; store.visible = true; true },
            delete = { store.events += "delete"; store.deleted = true },
        )
        assertThrows(IOException::class.java) {
            publisher.save(isCancelled = { false }) { out -> out.write(1); 1L }
        }
        assertTrue(store.deleted)
        assertFalse(store.visible)
        assertFalse("makeVisible" in store.events)
    }

    @Test
    fun `zero bytes written is a failure`() {
        val store = FakeStore()
        assertThrows(IOException::class.java) {
            store.publisher.save(isCancelled = { false }) { 0L }
        }
        assertTrue(store.deleted)
        assertFalse(store.visible)
    }

    @Test
    fun `cancellation before start never inserts anything`() {
        val store = FakeStore()
        assertThrows(DownloadCancelledException::class.java) {
            store.publisher.save(isCancelled = { true }) { 1L }
        }
        assertTrue(store.events.isEmpty())
        assertFalse(store.deleted)
    }

    @Test
    fun `cancellation arriving during write prevents publish and deletes entry`() {
        val store = FakeStore()
        var cancelled = false
        assertThrows(DownloadCancelledException::class.java) {
            store.publisher.save(isCancelled = { cancelled }) { out ->
                out.write(1)
                cancelled = true // скасування прийшло під час запису
                1L
            }
        }
        assertFalse(store.visible)
        assertTrue(store.deleted)
        assertFalse("makeVisible" in store.events)
        assertTrue("close" in store.events)
    }

    @Test
    fun `cancel before commit point discards pending file`() {
        val store = FakeStore()
        val registry = JobRegistry()
        val config = DownloadConfig(Quality.BEST, SaveMode.VIDEO_WITH_AUDIO, false, null, null)
        registry.add("job", "https://www.pinterest.com/pin/1/", config)
        val job = registry.takeNext()!!
        val published = store.publisher.save(isCancelled = { false }) { out -> out.write(1); 1L }

        assertTrue(registry.cancel(job.jobId))
        assertFalse("скасоване завдання не комітиться", registry.tryCommit(job.jobId))
        published.discard()

        assertTrue(store.deleted)
        assertFalse(store.visible)
        assertFalse("makeVisible" in store.events)
    }

    @Test
    fun `after commit point cancel is rejected and file stays published`() {
        val store = FakeStore()
        val registry = JobRegistry()
        val config = DownloadConfig(Quality.BEST, SaveMode.VIDEO_WITH_AUDIO, false, null, null)
        registry.add("job", "https://www.pinterest.com/pin/1/", config)
        val job = registry.takeNext()!!
        val published = store.publisher.save(isCancelled = { false }) { out -> out.write(1); 1L }

        assertTrue(registry.tryCommit(job.jobId))
        assertFalse("після commit скасування неможливе", registry.cancel(job.jobId))
        assertTrue(published.publish())
        published.discard()

        assertTrue(store.visible)
        assertFalse("опублікований файл не видаляється", store.deleted)
    }

    @Test
    fun `failed publish deletes pending entry`() {
        val store = FakeStore(makeVisibleResult = false)
        val published = store.publisher.save(isCancelled = { false }) { out -> out.write(1); 1L }
        assertFalse(published.publish())
        published.discard()
        assertTrue(store.deleted)
        assertFalse(store.visible)
    }

    @Test
    fun `size falls back to bytes written when query returns zero or null`() {
        val store = FakeStore(reportedSize = 0L)
        val published = store.publisher.save(isCancelled = { false }) { out ->
            out.write(ByteArray(7))
            7L
        }
        assertEquals(7L, published.sizeBytes)
    }
    @Test
    fun `SAF staging file is renamed only at publish and returns final document id`() {
        val events = mutableListOf<String>()
        val publisher = DocumentPublisher<String>(
            rename = { id, name ->
                events += "rename($id,$name)"
                "final:$name"
            },
            delete = { id -> events += "delete($id)" },
        )

        assertEquals("final:video.mp4", publisher.publish("staging-1", "video.mp4"))
        assertEquals(listOf("rename(staging-1,video.mp4)"), events)
        assertEquals("final:video.mp4", publisher.publish("staging-1", "video.mp4"))
        assertEquals(1, events.size)
    }

    @Test
    fun `SAF rename failure does not mark staging file published and can be discarded`() {
        val events = mutableListOf<String>()
        val publisher = DocumentPublisher<String>(
            rename = { _, _ -> events += "rename-failed"; null },
            delete = { id -> events += "delete($id)" },
        )

        assertEquals(null, publisher.publish("staging-2", "video.mp4"))
        publisher.discard("staging-2")
        assertEquals(listOf("rename-failed", "delete(staging-2)"), events)
        assertEquals(null, publisher.publish("staging-2", "video.mp4"))
    }

}

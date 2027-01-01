package com.pinsaver

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class MediaDownloaderTest {

    private lateinit var server: MockWebServer
    private lateinit var workDir: File

    private val initBytes = ByteArray(100) { it.toByte() }
    private val seg1 = ByteArray(300) { (it + 1).toByte() }
    private val seg2 = ByteArray(200) { (it + 2).toByte() }

    private fun fastRetrier(delays: MutableList<Long>? = null): HttpRetrier =
        HttpRetrier(sleeper = { ms -> delays?.add(ms) })

    private fun video(url: String, hls: Boolean = false) =
        PinMedia.Video("1", "t", url, hls, null, null)

    @Before
    fun setUp() {
        server = MockWebServer()
        workDir = Files.createTempDirectory("pinsaver-test").toFile()
    }

    @After
    fun tearDown() {
        server.shutdown()
        workDir.deleteRecursively()
    }

    private data class Event(val percent: Int?, val written: Long, val total: Long?)

    @Test
    fun `downloads progressive mp4 as is`() {
        val payload = ByteArray(5000) { (it % 251).toByte() }
        server.enqueue(MockResponse().setBody(okio.Buffer().write(payload)))
        server.start()

        val out = ByteArrayOutputStream()
        val result = MediaDownloader(OkHttpClient(), retrier = fastRetrier()).download(
            video(server.url("/v.mp4").toString()),
            workDir, out, SaveMode.VIDEO_WITH_AUDIO, Quality.BEST,
        ) { _, _, _ -> }

        assertEquals(5000L, result.bytesWritten)
        assertEquals("video/mp4", result.mimeType)
        assertEquals("mp4", result.format)
        assertTrue(out.toByteArray().contentEquals(payload))
        // Прямий стрім: жодних temp-файлів у workDir не створено.
        assertEquals(emptyList<String>(), workDir.list()?.toList().orEmpty())
    }

    @Test
    fun `concatenates hls video segments and honours byte ranges`() {
        val videoPlaylist = """
            #EXTM3U
            #EXT-X-MAP:URI="v.cmfv",BYTERANGE="100@0"
            #EXTINF:2
            #EXT-X-BYTERANGE:300@100
            v.cmfv
            #EXTINF:2
            #EXT-X-BYTERANGE:200@400
            v.cmfv
        """.trimIndent()
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=720x1280
            v.m3u8
        """.trimIndent()
        val full = initBytes + seg1 + seg2
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/master.m3u8" -> MockResponse().setBody(master)
                "/v.m3u8" -> MockResponse().setBody(videoPlaylist)
                "/v.cmfv" -> {
                    // Реальні CDN відповідають 206 із Content-Range на Range-запити.
                    val range = request.getHeader("Range")!!
                    val (from, to) = range.removePrefix("bytes=").split("-").map { it.toInt() }
                    MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Range", "bytes $from-$to/${full.size}")
                        .setBody(okio.Buffer().write(full.copyOfRange(from, to + 1)))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()

        val out = ByteArrayOutputStream()
        val result = MediaDownloader(OkHttpClient(), retrier = fastRetrier()).download(
            video(server.url("/master.m3u8").toString(), hls = true),
            workDir, out, SaveMode.VIDEO_ONLY, Quality.BEST,
        ) { _, _, _ -> }

        assertEquals(600L, result.bytesWritten)
        assertTrue(out.toByteArray().contentEquals(full))
    }

    @Test
    fun `slices requested byte ranges when server ignores range header`() {
        val resource = byteArrayOf(10, 11, 12, 13, 14, 15)
        val playlist = """
            #EXTM3U
            #EXT-X-MAP:URI="resource.bin",BYTERANGE="2@1"
            #EXTINF:1
            #EXT-X-BYTERANGE:3@3
            resource.bin
        """.trimIndent()
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=640x360
            v.m3u8
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/master.m3u8" -> MockResponse().setBody(master)
                "/v.m3u8" -> MockResponse().setBody(playlist)
                "/resource.bin" -> MockResponse().setBody(okio.Buffer().write(resource))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()

        val out = ByteArrayOutputStream()
        MediaDownloader(OkHttpClient(), retrier = fastRetrier()).download(
            video(server.url("/master.m3u8").toString(), hls = true),
            workDir, out, SaveMode.VIDEO_ONLY, Quality.BEST,
        ) { _, _, _ -> }

        assertTrue(out.toByteArray().contentEquals(byteArrayOf(11, 12, 13, 14, 15)))
    }

    @Test
    fun `accepts a correctly reported partial content response`() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=640x360
            v.m3u8
        """.trimIndent()
        val playlist = """
            #EXTM3U
            #EXTINF:1
            #EXT-X-BYTERANGE:3@2
            resource.bin
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/master.m3u8" -> MockResponse().setBody(master)
                "/v.m3u8" -> MockResponse().setBody(playlist)
                "/resource.bin" -> MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes 2-4/6")
                    .setBody(okio.Buffer().write(byteArrayOf(12, 13, 14)))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()

        val out = ByteArrayOutputStream()
        MediaDownloader(OkHttpClient(), retrier = fastRetrier()).download(
            video(server.url("/master.m3u8").toString(), hls = true),
            workDir, out, SaveMode.VIDEO_ONLY, Quality.BEST,
        ) { _, _, _ -> }

        assertTrue(out.toByteArray().contentEquals(byteArrayOf(12, 13, 14)))
    }

    @Test
    fun `fails on http error`() {
        server.enqueue(MockResponse().setResponseCode(403))
        server.start()
        val out = ByteArrayOutputStream()
        try {
            MediaDownloader(OkHttpClient(), retrier = fastRetrier()).download(
                video(server.url("/v.mp4").toString()),
                workDir, out, SaveMode.VIDEO_WITH_AUDIO, Quality.BEST,
            ) { _, _, _ -> }
            fail("очікували IOException")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("403"))
            assertEquals(0L, out.size().toLong())
        }
    }

    @Test
    fun `retries temporary 503 errors and then succeeds`() {
        val payload = ByteArray(2048) { 7 }
        val requests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = requests.incrementAndGet()
                return if (n <= 2) MockResponse().setResponseCode(503)
                else MockResponse().setBody(okio.Buffer().write(payload))
            }
        }
        server.start()
        val delays = mutableListOf<Long>()
        val out = ByteArrayOutputStream()
        val result = MediaDownloader(
            OkHttpClient(),
            retrier = HttpRetrier(sleeper = { delays.add(it) }),
        ).download(
            video(server.url("/v.mp4").toString()),
            workDir, out, SaveMode.VIDEO_WITH_AUDIO, Quality.BEST,
        ) { _, _, _ -> }

        assertEquals(2048L, result.bytesWritten)
        assertEquals(3, requests.get())
        assertEquals(listOf(500L, 1000L), delays)
    }

    @Test
    fun `honours Retry-After on 429`() {
        val payload = ByteArray(100) { 1 }
        val requests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = requests.incrementAndGet()
                return if (n == 1) {
                    MockResponse().setResponseCode(429).addHeader("Retry-After", "2")
                } else {
                    MockResponse().setBody(okio.Buffer().write(payload))
                }
            }
        }
        server.start()
        val delays = mutableListOf<Long>()
        val out = ByteArrayOutputStream()
        MediaDownloader(
            OkHttpClient(),
            retrier = HttpRetrier(sleeper = { delays.add(it) }),
        ).download(
            video(server.url("/v.mp4").toString()),
            workDir, out, SaveMode.VIDEO_WITH_AUDIO, Quality.BEST,
        ) { _, _, _ -> }

        assertEquals(2, requests.get())
        assertEquals(listOf(2000L), delays)
    }

    @Test
    fun `never retries forever and is bounded by max attempts`() {
        val requests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.incrementAndGet()
                return MockResponse().setResponseCode(503)
            }
        }
        server.start()
        val delays = mutableListOf<Long>()
        try {
            MediaDownloader(
                OkHttpClient(),
                retrier = HttpRetrier(sleeper = { delays.add(it) }),
            ).download(
                video(server.url("/v.mp4").toString()),
                workDir, ByteArrayOutputStream(), SaveMode.VIDEO_WITH_AUDIO, Quality.BEST,
            ) { _, _, _ -> }
            fail("очікували IOException")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("503"))
        }
        assertEquals(HttpRetry.MAX_ATTEMPTS, requests.get())
        assertEquals(listOf(500L, 1000L, 2000L), delays)
    }

    @Test
    fun `does not retry permanent 403`() {
        val requests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.incrementAndGet()
                return MockResponse().setResponseCode(403)
            }
        }
        server.start()
        try {
            MediaDownloader(OkHttpClient(), retrier = fastRetrier()).download(
                video(server.url("/v.mp4").toString()),
                workDir, ByteArrayOutputStream(), SaveMode.VIDEO_WITH_AUDIO, Quality.BEST,
            ) { _, _, _ -> }
            fail("очікували IOException")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("403"))
        }
        assertEquals(1, requests.get())
    }

    @Test
    fun `cancellation stops retries and throws cancelled`() {
        var cancelled = false
        val requests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.incrementAndGet()
                cancelled = true
                return MockResponse().setResponseCode(503)
            }
        }
        server.start()
        try {
            MediaDownloader(
                OkHttpClient(),
                isCancelled = { cancelled },
                retrier = HttpRetrier(sleeper = {}, isCancelled = { cancelled }),
            ).download(
                video(server.url("/v.mp4").toString()),
                workDir, ByteArrayOutputStream(), SaveMode.VIDEO_WITH_AUDIO, Quality.BEST,
            ) { _, _, _ -> }
            fail("очікували DownloadCancelledException")
        } catch (e: DownloadCancelledException) {
            // очікувано
        }
        assertEquals(1, requests.get())
    }

    @Test
    fun `hls with unknown segment sizes reports indeterminate progress instead of fake percent`() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=640x360
            v.m3u8
        """.trimIndent()
        val playlist = """
            #EXTM3U
            #EXTINF:2
            seg1.ts
            #EXTINF:2
            seg2.ts
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/master.m3u8" -> MockResponse().setBody(master)
                "/v.m3u8" -> MockResponse().setBody(playlist)
                "/seg1.ts" -> MockResponse().setBody(okio.Buffer().write(ByteArray(300) { 1 }))
                "/seg2.ts" -> MockResponse().setBody(okio.Buffer().write(ByteArray(200) { 2 }))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val events = mutableListOf<Event>()
        val out = ByteArrayOutputStream()
        val result = MediaDownloader(OkHttpClient(), retrier = fastRetrier()).download(
            video(server.url("/master.m3u8").toString(), hls = true),
            workDir, out, SaveMode.VIDEO_ONLY, Quality.BEST,
        ) { percent, written, total -> events.add(Event(percent, written, total)) }

        assertEquals(500L, result.bytesWritten)
        // Під час завантаження (до копіювання) відсоток має бути null, а не вигаданий.
        val downloadEvents = events.filter { it.percent == null }
        assertTrue("мають бути indeterminate-події", downloadEvents.isNotEmpty())
        assertTrue(downloadEvents.all { it.total == null })
        // Жодного штучного відсотка в діапазоні 1..79 під час невідомого розміру.
        assertTrue(events.none { it.percent != null && it.percent in 1..79 })
        // Наприкінці — реальні 100%.
        assertEquals(100, events.last().percent)
    }

    @Test
    fun `known byte-size hls progress is monotonic`() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=640x360
            v.m3u8
        """.trimIndent()
        val playlist = """
            #EXTM3U
            #EXT-X-BYTERANGE:300@0
            seg.bin
            #EXTINF:2
            #EXT-X-BYTERANGE:200@300
            seg.bin
        """.trimIndent()
        val full = ByteArray(500) { (it % 255).toByte() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/master.m3u8" -> MockResponse().setBody(master)
                "/v.m3u8" -> MockResponse().setBody(playlist)
                "/seg.bin" -> {
                    val range = request.getHeader("Range")!!
                    val (from, to) = range.removePrefix("bytes=").split("-").map { it.toInt() }
                    MockResponse().setResponseCode(206)
                        .addHeader("Content-Range", "bytes $from-$to/${full.size}")
                        .setBody(okio.Buffer().write(full.copyOfRange(from, to + 1)))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val percents = mutableListOf<Int>()
        MediaDownloader(OkHttpClient(), retrier = fastRetrier()).download(
            video(server.url("/master.m3u8").toString(), hls = true),
            workDir, ByteArrayOutputStream(), SaveMode.VIDEO_ONLY, Quality.BEST,
        ) { percent, _, _ -> percent?.let { percents.add(it) } }

        assertTrue(percents.isNotEmpty())
        assertTrue(percents.all { it in 0..100 })
        assertEquals(percents.sorted(), percents)
        assertEquals(100, percents.last())
    }
}

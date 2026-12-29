package com.pinsaver

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class MediaDownloaderTest {

    private lateinit var server: MockWebServer
    private lateinit var workDir: File

    private val initBytes = ByteArray(100) { it.toByte() }
    private val seg1 = ByteArray(300) { (it + 1).toByte() }
    private val seg2 = ByteArray(200) { (it + 2).toByte() }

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

    @Test
    fun `downloads progressive mp4 as is`() {
        val payload = ByteArray(5000) { (it % 251).toByte() }
        server.enqueue(MockResponse().setBody(okio.Buffer().write(payload)))
        server.start()

        val out = ByteArrayOutputStream()
        val written = MediaDownloader(OkHttpClient()).download(
            PinMedia.Video("1", "t", server.url("/v.mp4").toString(), hls = false, null, null),
            workDir, out, SaveMode.VIDEO_WITH_AUDIO, Quality.BEST,
        ) { _, _, _ -> }

        assertEquals(5000L, written)
        assertTrue(out.toByteArray().contentEquals(payload))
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
        val written = MediaDownloader(OkHttpClient()).download(
            PinMedia.Video("1", "t", server.url("/master.m3u8").toString(), hls = true, null, null),
            workDir, out, SaveMode.VIDEO_ONLY, Quality.BEST,
        ) { _, _, _ -> }

        assertEquals(600L, written)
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
        MediaDownloader(OkHttpClient()).download(
            PinMedia.Video("2", "t", server.url("/master.m3u8").toString(), hls = true, null, null),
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
        MediaDownloader(OkHttpClient()).download(
            PinMedia.Video("3", "t", server.url("/master.m3u8").toString(), hls = true, null, null),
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
            MediaDownloader(OkHttpClient()).download(
                PinMedia.Video("1", "t", server.url("/v.mp4").toString(), hls = false, null, null),
                workDir, out, SaveMode.VIDEO_WITH_AUDIO, Quality.BEST,
            ) { _, _, _ -> }
            throw AssertionError("очікували IOException")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("403"))
            assertEquals(0L, out.size().toLong())
        }
    }
}

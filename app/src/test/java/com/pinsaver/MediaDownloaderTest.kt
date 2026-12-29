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

    // Довільні байти: HLS-конкатенація не залежить від вмісту.
    private val initBytes = ByteArray(100) { it.toByte() }
    private val seg1 = ByteArray(300) { (it + 1).toByte() }
    private val seg2 = ByteArray(200) { (it + 2).toByte() }
    private val audioInit = ByteArray(50) { (it + 3).toByte() }
    private val audioSeg = ByteArray(80) { (it + 4).toByte() }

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
            workDir,
            out,
            SaveMode.VIDEO_WITH_AUDIO,
            Quality.BEST,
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
                    val range = request.getHeader("Range")!!
                    val (from, to) = range.removePrefix("bytes=").split("-").map { it.toInt() }
                    MockResponse().setBody(okio.Buffer().write(full.copyOfRange(from, to + 1)))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()

        val videoFile = File(workDir, "video.m4s")
        val out = ByteArrayOutputStream()
        // Без аудіо: muxet не викликається, відео копіюється як є.
        val downloader = MediaDownloader(OkHttpClient())
        val written = downloader.download(
            PinMedia.Video("1", "t", server.url("/master.m3u8").toString(), hls = true, null, null),
            workDir,
            out,
            SaveMode.VIDEO_ONLY,
            Quality.BEST,
        ) { _, _, _ -> }

        assertEquals(600L, written)
        assertTrue(videoFile.exists())
        assertTrue(out.toByteArray().contentEquals(full))
    }

    @Test
    fun `fails on http error`() {
        server.enqueue(MockResponse().setResponseCode(403))
        server.start()
        val out = ByteArrayOutputStream()
        try {
            MediaDownloader(OkHttpClient()).download(
                PinMedia.Video("1", "t", server.url("/v.mp4").toString(), hls = false, null, null),
                workDir,
                out,
                SaveMode.VIDEO_WITH_AUDIO,
                Quality.BEST,
            ) { _, _, _ -> }
            throw AssertionError("очікували IOException")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("403"))
            assertEquals(0L, out.size().toLong())
        }
    }
}

package com.pinsaver

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PinApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: PinApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = PinApi(OkHttpClient(), server.url("/").toString().trimEnd('/'))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun pinJson(videoList: String? = null, storyVideoList: String? = null): String {
        val videos = if (videoList != null) """{"video_list":$videoList}""" else "null"
        val story = if (storyVideoList != null) {
            """{"pages":[{"blocks":[{"video":{"video_list":$storyVideoList}}]}]}"""
        } else {
            "null"
        }
        return """
            {"resource_response":{"status":"success","data":{
              "id":"123","title":"Cute cat","grid_title":"grid",
              "videos":$videos,
              "story_pin_data":$story
            }}}
        """.trimIndent()
    }

    private fun enqueue(json: String) {
        server.enqueue(MockResponse().setBody(json).addHeader("Content-Type", "application/json"))
    }

    @Test
    fun `prefers the highest progressive resolution`() {
        enqueue(
            pinJson(
                videoList = """{
                    "V_720P": {"url":"https://cdn/720.mp4","width":720,"height":1280},
                    "V_480P": {"url":"https://cdn/480.mp4","width":480,"height":854}
                }""",
            ),
        )
        val media = api.fetch("123") as PinMedia.Video
        assertEquals("https://cdn/720.mp4", media.url)
        assertEquals(false, media.hls)
        assertEquals("Cute cat", media.title)
    }

    @Test
    fun `respects progressive quality cap`() {
        enqueue(
            pinJson(
                videoList = """{
                    "V_1080P": {"url":"https://cdn/1080.mp4","width":1080,"height":1920},
                    "V_720P": {"url":"https://cdn/720.mp4","width":720,"height":1280},
                    "V_480P": {"url":"https://cdn/480.mp4","width":480,"height":854}
                }""",
            ),
        )
        val media = api.fetch("123", Quality.P720) as PinMedia.Video
        assertEquals("https://cdn/720.mp4", media.url)
        assertEquals(1280, media.height)
    }

    @Test
    fun `uses hls when no progressive rendition meets quality cap`() {
        enqueue(
            pinJson(
                videoList = """{
                    "V_1080P": {"url":"https://cdn/1080.mp4","width":1080,"height":1920},
                    "V_HLSV3": {"url":"https://cdn/master.m3u8"}
                }""",
            ),
        )
        val media = api.fetch("123", Quality.P720) as PinMedia.Video
        assertTrue(media.hls)
        assertEquals("https://cdn/master.m3u8", media.url)
    }

    @Test
    fun `falls back to hls when only m3u8`() {
        enqueue(
            pinJson(
                storyVideoList = """{
                    "V_HLSV3_MOBILE": {"url":"https://cdn/master.m3u8"}
                }""",
            ),
        )
        val media = api.fetch("123") as PinMedia.Video
        assertEquals(true, media.hls)
        assertEquals("https://cdn/master.m3u8", media.url)
    }

    @Test
    fun `image pin is not a video`() {
        enqueue(pinJson())
        assertEquals(PinMedia.NotVideo, api.fetch("123"))
    }

    @Test
    fun `requests the PinResource endpoint with pin id`() {
        enqueue(pinJson())
        api.fetch("123")
        val request = server.takeRequest()
        assertTrue(request.path!!.startsWith("/resource/PinResource/get/?data="))
        assertTrue(request.path!!.contains("123"))
        assertEquals(PinApi.USER_AGENT, request.getHeader("User-Agent"))
    }
}

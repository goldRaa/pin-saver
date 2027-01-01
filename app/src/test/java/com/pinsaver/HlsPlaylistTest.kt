package com.pinsaver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HlsPlaylistTest {

    private val master = """
        #EXTM3U
        #EXT-X-VERSION:6
        #EXT-X-INDEPENDENT-SEGMENTS
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio1",NAME="English",LANGUAGE="eng",DEFAULT=YES,AUTOSELECT=YES,URI="abc_audio.m3u8",CHANNELS="2"
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio2",NAME="Spanish",LANGUAGE="spa",URI="abc_audio_es.m3u8",CHANNELS="2"
        #EXT-X-STREAM-INF:BANDWIDTH=1139632,CODECS="avc1.64001E,mp4a.40.29",RESOLUTION=256x456,AUDIO="audio1"
        abc_240w.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=6509856,CODECS="avc1.640020,mp4a.40.29",RESOLUTION=704x1254,AUDIO="audio2"
        abc_720w.m3u8
    """.trimIndent()

    private val media = """
        #EXTM3U
        #EXT-X-TARGETDURATION:2
        #EXT-X-VERSION:6
        #EXT-X-MEDIA-SEQUENCE:1
        #EXT-X-PLAYLIST-TYPE:VOD
        #EXT-X-INDEPENDENT-SEGMENTS
        #EXT-X-MAP:URI="abc_720w.cmvf",BYTERANGE="999@0"
        #EXTINF:2
        #EXT-X-BYTERANGE:1489921@1135
        abc_720w.cmvf
        #EXTINF:2
        #EXT-X-BYTERANGE:1453896@1491056
        abc_720w.cmvf
        #EXTINF:1.5
        #EXT-X-BYTERANGE:900000
        abc_720w.cmvf
    """.trimIndent()

    private val base = "https://v1.pinimg.com/videos/iht/hls/be/d9/b1/abc.m3u8"

    @Test
    fun `parses the shorter frame edge for portrait quality caps`() {
        val variants = HlsPlaylist.parseMaster(master, base)
        assertEquals(2, variants.size)
        assertEquals(256, variants[0].qualityDimension)
        assertEquals(704, variants[1].qualityDimension)
        assertEquals("audio2", variants[1].audioGroup)
        assertEquals(true, variants[1].hasAudioCodec)
    }

    @Test
    fun `uses the shorter edge for landscape quality caps too`() {
        val landscape = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2000,CODECS="avc1.640020,mp4a.40.2",RESOLUTION=1280x720
            landscape.m3u8
        """.trimIndent()
        val variant = HlsPlaylist.parseMaster(landscape, base).single()
        assertEquals(720, variant.qualityDimension)
        assertEquals(true, variant.hasAudioCodec)
    }

    @Test
    fun `parses audio renditions with their group ids`() {
        assertEquals(
            listOf(
                HlsPlaylist.AudioRendition(
                    "audio1", "https://v1.pinimg.com/videos/iht/hls/be/d9/b1/abc_audio.m3u8",
                    isDefault = true, autoSelect = true,
                ),
                HlsPlaylist.AudioRendition(
                    "audio2", "https://v1.pinimg.com/videos/iht/hls/be/d9/b1/abc_audio_es.m3u8",
                    isDefault = false, autoSelect = false,
                ),
            ),
            HlsPlaylist.parseAudioRenditions(master, base),
        )
    }

    @Test
    fun `parses init map and byte ranges`() {
        val m = HlsPlaylist.parseMedia(media, base)
        assertEquals(HlsPlaylist.Range("https://v1.pinimg.com/videos/iht/hls/be/d9/b1/abc_720w.cmvf", 0, 999), m.init)
        assertEquals(3, m.segments.size)
        assertEquals(1135L, m.segments[0].offset)
        assertEquals(1489921L, m.segments[0].length)
        assertEquals(1491056L, m.segments[1].offset)
        assertEquals(1491056L + 1453896L, m.segments[2].offset)
        assertEquals(900000L, m.segments[2].length)
        assertEquals(5.5, m.durationSeconds, 0.001)
    }

    @Test
    fun `resolves relative and absolute urls`() {
        assertEquals(
            "https://v1.pinimg.com/x/y.m3u8",
            HlsPlaylist.resolve(base, "x/y.m3u8").replace("/videos/iht/hls/be/d9/b1/", "/"),
        )
        assertEquals("https://cdn.example.com/a/b.ts", HlsPlaylist.resolve(base, "https://cdn.example.com/a/b.ts"))
        assertEquals("https://v1.pinimg.com/root.m3u8", HlsPlaylist.resolve(base, "/root.m3u8"))
    }

    @Test
    fun `whole resource segment has no range`() {
        val text = "#EXTM3U\n#EXTINF:2\nseg1.ts\n"
        val m = HlsPlaylist.parseMedia(text, base)
        assertEquals(1, m.segments.size)
        assertEquals(-1L, m.segments[0].length)
        assertEquals(-1L, m.segments[0].length)
        assertNull(m.init)
    }

    @Test
    fun `expected bytes is null when any segment size is unknown`() {
        val unknown = HlsPlaylist.parseMedia("#EXTM3U\n#EXTINF:2\nseg1.ts\n", base)
        assertNull(HlsPlaylist.expectedBytes(unknown))
        val known = HlsPlaylist.parseMedia(media, base)
        assertEquals(999L + 1489921L + 1453896L + 900000L, HlsPlaylist.expectedBytes(known))
    }

    @Test
    fun `detects unsupported aes encryption`() {
        val text = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
            #EXTINF:2
            seg1.ts
        """.trimIndent()
        assertEquals(true, HlsPlaylist.parseMedia(text, base).encrypted)
        val clear = """
            #EXTM3U
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:2
            seg1.ts
        """.trimIndent()
        assertEquals(false, HlsPlaylist.parseMedia(clear, base).encrypted)
    }

    @Test
    fun `reports endlist presence and parses playlist without it`() {
        val noEnd = "#EXTM3U\n#EXTINF:2\nseg1.ts\n"
        val m1 = HlsPlaylist.parseMedia(noEnd, base)
        assertEquals(false, m1.endList)
        assertEquals(1, m1.segments.size)
        val withEnd = "${noEnd.trimEnd()}\n#EXT-X-ENDLIST\n"
        assertEquals(true, HlsPlaylist.parseMedia(withEnd, base).endList)
    }

    @Test
    fun `init map without byterange means whole resource and first map wins`() {
        val text = """
            #EXTM3U
            #EXT-X-MAP:URI="init1.mp4"
            #EXTINF:2
            s1.m4s
            #EXT-X-MAP:URI="init2.mp4"
            #EXTINF:2
            s2.m4s
        """.trimIndent()
        val m = HlsPlaylist.parseMedia(text, base)
        assertEquals(HlsPlaylist.Range("https://v1.pinimg.com/videos/iht/hls/be/d9/b1/init1.mp4", 0, -1), m.init)
        assertEquals(2, m.segments.size)
        assertNull(HlsPlaylist.expectedBytes(m))
    }

    @Test
    fun `garbage playlist produces empty media without crash`() {
        val m = HlsPlaylist.parseMedia("", base)
        assertEquals(0, m.segments.size)
        assertEquals(0.0, m.durationSeconds, 0.0001)
        assertNull(m.init)
        assertEquals(0L, HlsPlaylist.expectedBytes(m))
    }
}

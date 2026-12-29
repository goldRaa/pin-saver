package com.pinsaver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HlsPlaylistTest {

    // Реальний master-плейлист Pinterest (скорочено до 2 варіантів).
    private val master = """
        #EXTM3U
        #EXT-X-VERSION:6
        #EXT-X-INDEPENDENT-SEGMENTS

        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio1",NAME="1",LANGUAGE="eng",AUTOSELECT=YES,URI="abc_audio.m3u8",CHANNELS="2"
        #EXT-X-STREAM-INF:BANDWIDTH=1139632,AVERAGE-BANDWIDTH=1061762,CODECS="avc1.64001E,mp4a.40.29",RESOLUTION=256x456,FRAME-RATE=60,AUDIO="audio1"
        abc_240w.m3u8

        #EXT-X-STREAM-INF:BANDWIDTH=6509856,AVERAGE-BANDWIDTH=6214624,CODECS="avc1.640020,mp4a.40.29",RESOLUTION=704x1254,FRAME-RATE=60,AUDIO="audio1"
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
    fun `parses master variants and picks highest bandwidth`() {
        val variants = HlsPlaylist.parseMaster(master, base)
        assertEquals(2, variants.size)
        val best = variants.maxByOrNull { it.bandwidth }!!
        assertEquals("https://v1.pinimg.com/videos/iht/hls/be/d9/b1/abc_720w.m3u8", best.url)
        assertEquals(704, best.height)
    }

    @Test
    fun `parses audio rendition`() {
        assertEquals(
            listOf("https://v1.pinimg.com/videos/iht/hls/be/d9/b1/abc_audio.m3u8"),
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
        // Третій сегмент без offset: продовження попереднього.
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
        assertNull(m.init)
    }
}

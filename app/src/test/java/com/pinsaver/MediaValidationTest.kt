package com.pinsaver

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaValidationTest {

    private fun inspection(
        hasVideo: Boolean = true,
        hasAudio: Boolean = false,
        videoReadable: Boolean = hasVideo,
        audioReadable: Boolean = hasAudio,
    ) = MediaInspection(
        hasVideo = hasVideo,
        hasAudio = hasAudio,
        videoReadable = videoReadable,
        audioReadable = audioReadable,
        durationUs = 1000L,
        width = if (hasVideo) 720 else null,
        height = if (hasVideo) 1280 else null,
    )

    @Test
    fun `video with audio accepts valid file`() {
        assertTrue(MediaValidator.isAcceptable(SaveMode.VIDEO_WITH_AUDIO, inspection(hasAudio = true)))
    }

    @Test
    fun `video with audio tolerates silent source`() {
        // Джерело Pinterest може бути без звукової доріжки — це валідний результат.
        assertTrue(MediaValidator.isAcceptable(SaveMode.VIDEO_WITH_AUDIO, inspection(hasAudio = false)))
    }

    @Test
    fun `video only rejects audio-only file`() {
        assertFalse(
            MediaValidator.isAcceptable(
                SaveMode.VIDEO_ONLY,
                inspection(hasVideo = false, hasAudio = true),
            ),
        )
    }

    @Test
    fun `audio only requires readable audio track`() {
        assertTrue(
            MediaValidator.isAcceptable(
                SaveMode.AUDIO_ONLY,
                inspection(hasVideo = true, hasAudio = true),
            ),
        )
        assertFalse(MediaValidator.isAcceptable(SaveMode.AUDIO_ONLY, inspection(hasAudio = false)))
    }

    @Test
    fun `unreadable tracks reject file`() {
        assertFalse(
            MediaValidator.isAcceptable(
                SaveMode.VIDEO_WITH_AUDIO,
                inspection(videoReadable = false),
            ),
        )
        assertFalse(
            MediaValidator.isAcceptable(
                SaveMode.AUDIO_ONLY,
                inspection(hasAudio = true, audioReadable = false),
            ),
        )
    }

    @Test
    fun `empty container with no tracks is rejected for every mode`() {
        val empty = inspection(hasVideo = false, hasAudio = false)
        SaveMode.entries.forEach { mode ->
            assertFalse("mode $mode", MediaValidator.isAcceptable(mode, empty))
        }
    }
}

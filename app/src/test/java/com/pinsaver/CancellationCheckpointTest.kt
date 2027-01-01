package com.pinsaver

import android.net.Uri
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/**
 * Перевіряє, що точки скасування спрацьовують ДО звернення до Android
 * MediaExtractor/MediaMuxer. Повне переривання посеред муксу/екстракції
 * потребує реального пристрою/інструментальних тестів (native-код).
 */
@RunWith(RobolectricTestRunner::class)
class CancellationCheckpointTest {

    @Test
    fun `muxer aborts before touching Android media apis when cancelled`() {
        val dir = Files.createTempDirectory("pinsaver-mux-cancel").toFile()
        try {
            val video = File(dir, "video.fmp4").apply { writeBytes(ByteArray(16)) }
            val audio = File(dir, "audio.fmp4").apply { writeBytes(ByteArray(16)) }
            val out = ByteArrayOutputStream()
            assertThrows(DownloadCancelledException::class.java) {
                FMp4Muxer(video, audio, isCancelled = { true }).muxTo(out)
            }
            assertFalse(File(dir, "muxed.mp4").exists())
            assertThrows(DownloadCancelledException::class.java) {
                FMp4Muxer(video, audio, isCancelled = { true }).muxTo(out) { _, _, _ -> }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `track extractor aborts before touching Android media apis when cancelled`() {
        val dir = Files.createTempDirectory("pinsaver-extract-cancel").toFile()
        try {
            val input = File(dir, "in.mp4").apply { writeBytes(ByteArray(16)) }
            val output = File(dir, "out.mp4")
            assertThrows(DownloadCancelledException::class.java) {
                Mp4TrackExtractor.extract(input, output, audio = false, isCancelled = { true })
            }
            assertFalse(output.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `validator aborts before opening media when cancelled`() {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://com.pinsaver.test/file/1")
        assertThrows(DownloadCancelledException::class.java) {
            MediaValidator.inspect(context, uri, isCancelled = { true })
        }
        assertThrows(DownloadCancelledException::class.java) {
            MediaValidator.requireValid(context, uri, SaveMode.VIDEO_WITH_AUDIO, isCancelled = { true })
        }
    }
}

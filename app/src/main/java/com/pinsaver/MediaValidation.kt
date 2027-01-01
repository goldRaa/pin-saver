package com.pinsaver

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import java.io.IOException
import java.nio.ByteBuffer

/** Що вдалося прочитати з готового файла через MediaExtractor. */
data class MediaInspection(
    val hasVideo: Boolean,
    val hasAudio: Boolean,
    val videoReadable: Boolean,
    val audioReadable: Boolean,
    val durationUs: Long?,
    val width: Int?,
    val height: Int?,
)

/**
 * Перевірка цілісності готового медіафайлу перед додаванням у History.
 * HTTP 200 ще не означає валідний MP4 — файл має відкриватися MediaExtractor
 * і містити доріжки, потрібні для обраного режиму.
 *
 * [isCancelled] перевіряється до відкриття файла, між доріжками та навколо
 * читання семплу; скасування перериває перевірку з [DownloadCancelledException].
 */
object MediaValidator {

    /**
     * Логіка прийнятності (тестується окремо від Android API):
     * - VIDEO_ONLY — потрібна читабельна відеодоріжка;
     * - AUDIO_ONLY — читабельна аудіодоріжка;
     * - VIDEO_WITH_AUDIO — потрібне відео; звук не обов'язковий, бо джерело
     *   Pinterest може бути німим відео (це валідний результат).
     */
    fun isAcceptable(mode: SaveMode, inspection: MediaInspection): Boolean = when (mode) {
        SaveMode.VIDEO_ONLY -> inspection.hasVideo && inspection.videoReadable
        SaveMode.AUDIO_ONLY -> inspection.hasAudio && inspection.audioReadable
        SaveMode.VIDEO_WITH_AUDIO -> inspection.hasVideo && inspection.videoReadable
    }

    fun inspect(
        context: Context,
        uri: Uri,
        isCancelled: () -> Boolean = { false },
    ): MediaInspection {
        if (isCancelled()) throw DownloadCancelledException()
        val extractor = MediaExtractor()
        try {
            if (isCancelled()) throw DownloadCancelledException()
            extractor.setDataSource(context, uri, null)
            var hasVideo = false
            var hasAudio = false
            var videoReadable = false
            var audioReadable = false
            var durationUs: Long? = null
            var width: Int? = null
            var height: Int? = null
            for (i in 0 until extractor.trackCount) {
                if (isCancelled()) throw DownloadCancelledException()
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    hasVideo = true
                    if (width == null && format.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = format.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (height == null && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = format.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    if (durationUs == null) durationUs = readDurationUs(format)
                    if (hasReadableSample(extractor, i, format, isCancelled)) videoReadable = true
                } else if (mime.startsWith("audio/")) {
                    hasAudio = true
                    if (durationUs == null) durationUs = readDurationUs(format)
                    if (hasReadableSample(extractor, i, format, isCancelled)) audioReadable = true
                }
            }
            if (isCancelled()) throw DownloadCancelledException()
            return MediaInspection(
                hasVideo = hasVideo,
                hasAudio = hasAudio,
                videoReadable = videoReadable,
                audioReadable = audioReadable,
                durationUs = durationUs,
                width = width,
                height = height,
            )
        } catch (e: DownloadCancelledException) {
            throw e
        } catch (e: IOException) {
            throw IOException("файл не відкривається як медіа: ${e.message}", e)
        } finally {
            extractor.release()
        }
    }

    fun requireValid(
        context: Context,
        uri: Uri,
        mode: SaveMode,
        isCancelled: () -> Boolean = { false },
    ): MediaInspection {
        if (isCancelled()) throw DownloadCancelledException()
        val inspection = inspect(context, uri, isCancelled)
        if (isCancelled()) throw DownloadCancelledException()
        if (!isAcceptable(mode, inspection)) {
            throw IOException(
                "файл не пройшов перевірку цілісності (режим $mode, " +
                    "відео=${inspection.videoReadable}, аудіо=${inspection.audioReadable})",
            )
        }
        return inspection
    }

    private fun readDurationUs(format: MediaFormat): Long? =
        if (format.containsKey(MediaFormat.KEY_DURATION)) {
            runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrNull()
        } else {
            null
        }

    private fun hasReadableSample(
        extractor: MediaExtractor,
        track: Int,
        format: MediaFormat,
        isCancelled: () -> Boolean,
    ): Boolean {
        if (isCancelled()) throw DownloadCancelledException()
        val readable = try {
            extractor.selectTrack(track)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val size = runCatching { extractor.sampleSize }.getOrDefault(0)
                if (size > 0) return true
                if (size < 0) return false
            }
            val declared = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                runCatching { format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(0)
            } else {
                0
            }
            val cap = maxOf(1 shl 20, declared).coerceAtMost(16 shl 20)
            val buffer = ByteBuffer.allocate(cap)
            extractor.readSampleData(buffer, 0) >= 0
        } catch (e: DownloadCancelledException) {
            throw e
        } catch (e: Exception) {
            false
        } finally {
            runCatching { extractor.unselectTrack(track) }
        }
        if (isCancelled()) throw DownloadCancelledException()
        return readable
    }
}

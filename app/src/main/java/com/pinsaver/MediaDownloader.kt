package com.pinsaver

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** Завантаження відео/звіку піна та запис у вказаний OutputStream. */
class MediaDownloader(private val client: OkHttpClient) {

    /**
     * Колбек прогресу: [percent] у 0..100, скільки байтів уже записано з
     * очікуваного [total] (null, якщо обсяг заздалегідь невідомий).
     */
    fun interface Progress {
        fun onProgress(percent: Int, written: Long, total: Long?)
    }

    /**
     * Завантажує вміст піна за [mode] у [out] і повертає кількість байтів.
     *
     * HLS: прогрес 0–80% — завантаження потоків, 80–100% — мукс/копія,
     * тож смуга росте рівно, без стрибків назад.
     */
    fun download(
        video: PinMedia.Video,
        workDir: File,
        out: OutputStream,
        mode: SaveMode,
        quality: Quality,
        progress: Progress,
    ): Long {
        if (!video.hls) {
            return copyUrl(video.url, out) { _, written, total ->
                progress.onProgress(percentOf(written, total), written, total)
            }
        }

        val masterText = getText(video.url)
        val audioUrls = HlsPlaylist.parseAudioRenditions(masterText, video.url)

        if (mode == SaveMode.AUDIO_ONLY) {
            val audioUrl = audioUrls.firstOrNull() ?: throw IOException("У піна без аудіодоріжки")
            val audioMedia = HlsPlaylist.parseMedia(getText(audioUrl), audioUrl)
            if (audioMedia.segments.isEmpty()) throw IOException("HLS: немає аудіосегментів")
            val audioFile = File(workDir, "audio.m4s")
            return streamSegments(audioMedia, audioFile, progress, 0, 90)
                .let { size -> copyFile(audioFile, out, progress, 90, 100, size) }
        }

        val variants = HlsPlaylist.parseMaster(masterText, video.url)
            .filter { it.height == 0 || quality.capHeight == 0 || it.height <= quality.capHeight }
        val best = variants.maxByOrNull { it.bandwidth }
            ?: throw IOException("HLS: немає варіантів якості нижче ${quality.capHeight}p")
        val videoMedia = HlsPlaylist.parseMedia(getText(best.url), best.url)
        if (videoMedia.segments.isEmpty()) throw IOException("HLS: немає відеосегментів")

        val audioMedia = if (mode == SaveMode.VIDEO_WITH_AUDIO) {
            audioUrls.firstOrNull()?.let { HlsPlaylist.parseMedia(getText(it), it) }
                ?.takeIf { it.segments.isNotEmpty() }
        } else {
            null
        }

        val videoExpected = expectedBytes(videoMedia)
        val audioExpected = audioMedia?.let(::expectedBytes) ?: 0
        val grandTotal = (videoExpected + audioExpected).coerceAtLeast(1)

        val videoFile = File(workDir, "video.m4s")
        downloadSegments(videoMedia, videoFile, grandTotal, progress) { done ->
            (done * 80 / grandTotal).toInt()
        }

        val audioFile = File(workDir, "audio.m4s")
        var audioBytes = 0L
        if (audioMedia != null) {
            downloadSegments(audioMedia, audioFile, grandTotal, progress) { done ->
                ((videoExpected + done) * 80 / grandTotal).toInt()
            }
            audioBytes = audioFile.length()
        }

        if (audioBytes > 0) {
            FMp4Muxer(videoFile, audioFile).muxTo(out) { _, written, total ->
                val muxTotal = (total ?: grandTotal).coerceAtLeast(1)
                val p = (80 + written * 20 / muxTotal).toInt().coerceIn(80, 100)
                progress.onProgress(p, written, muxTotal)
            }
        } else {
            copyFile(videoFile, out, progress, 80, 100, videoExpected)
        }
        return videoFile.length() + audioBytes
    }

    /** Качає сегменти у файл; [percentOfDone] відображає локальний прогрес у загальний. */
    private fun downloadSegments(
        media: HlsPlaylist.Media,
        target: File,
        grandTotal: Long,
        progress: MediaDownloader.Progress,
        percentOfDone: (Long) -> Int,
    ) {
        var written = 0L
        target.outputStream().buffered(1 shl 16).use { out ->
            media.init?.let { init ->
                written += copyRange(init, out)
                progress.onProgress(percentOfDone(written).coerceIn(0, 80), written, grandTotal)
            }
            for (segment in media.segments) {
                written += copyRange(segment, out)
                progress.onProgress(percentOfDone(written).coerceIn(0, 80), written, grandTotal)
            }
        }
    }

    /** Алій для аудіо: сегменти → файл → вихід із власним прогресом. */
    private fun streamSegments(
        media: HlsPlaylist.Media,
        target: File,
        progress: MediaDownloader.Progress,
        start: Int,
        end: Int,
    ): Long {
        val total = expectedBytes(media).coerceAtLeast(1)
        var written = 0L
        target.outputStream().buffered(1 shl 16).use { out ->
            media.init?.let { written += copyRange(it, out) }
            for (segment in media.segments) written += copyRange(segment, out)
        }
        progress.onProgress(((start + (end - start) * written / total)).toInt(), written, total)
        return written
    }

    private fun copyFile(
        source: File,
        out: OutputStream,
        progress: MediaDownloader.Progress,
        start: Int,
        end: Int,
        total: Long?,
    ): Long {
        val safeTotal = (total ?: source.length()).coerceAtLeast(1)
        var written = 0L
        source.inputStream().buffered(1 shl 16).use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                out.write(buffer, 0, read)
                written += read
                val percent = start + (end - start) * written / safeTotal
                progress.onProgress(percent.toInt().coerceIn(start, end), written, safeTotal)
            }
        }
        return written
    }

    private fun expectedBytes(media: HlsPlaylist.Media): Long =
        media.segments.sumOf { it.length.coerceAtLeast(0) } + (media.init?.length?.coerceAtLeast(0) ?: 0)

    private fun copyUrl(url: String, out: OutputStream, progress: Progress): Long {
        val request = Request.Builder().url(url).header("User-Agent", PinApi.USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} для $url")
            val body = response.body ?: throw IOException("порожня відповідь для $url")
            val total = body.contentLength().takeIf { it > 0 }
            val source = body.source()
            var written = 0L
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = source.read(buffer)
                if (read == -1) break
                out.write(buffer, 0, read)
                written += read
                progress.onProgress(percentOf(written, total), written, total)
            }
            return written
        }
    }

    private fun copyRange(range: HlsPlaylist.Range, out: OutputStream): Long {
        val requestBuilder = Request.Builder()
            .url(range.uri)
            .header("User-Agent", PinApi.USER_AGENT)
        if (range.length >= 0) {
            requestBuilder.header("Range", "bytes=${range.offset}-${range.offset + range.length - 1}")
        }
        client.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} для ${range.uri}")
            val body = response.body ?: throw IOException("порожня відповідь для ${range.uri}")
            val copied = body.byteStream().copyTo(out, 1 shl 16)
            if (range.length >= 0 && copied != range.length) {
                throw IOException("Range: очікували ${range.length} байтів, отримали $copied")
            }
            return copied
        }
    }

    private fun getText(url: String): String {
        val request = Request.Builder().url(url).header("User-Agent", PinApi.USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} для $url")
            return response.body?.string() ?: throw IOException("порожня відповідь для $url")
        }
    }

    private fun percentOf(written: Long, total: Long?): Int =
        if (total != null && total > 0) (written * 100 / total).toInt().coerceIn(0, 100) else 0
}

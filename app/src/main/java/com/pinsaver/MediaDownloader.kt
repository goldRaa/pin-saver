package com.pinsaver

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Завантаження відео/звуку піна та запис у вказаний OutputStream.
 *
 * Результат містить РЕАЛЬНУ кількість байтів, записаних у кінцевий output
 * (а не розмір проміжних завантажених джерел).
 */
class MediaDownloader(
    private val client: OkHttpClient,
    private val isCancelled: () -> Boolean = { false },
    retrier: HttpRetrier? = null,
) {

    fun interface Progress {
        /**
         * @param percent 0..100 у межах поточної фази, або null — точний відсоток
         *   недостовірний (наприклад, HLS-сегменти без BYTERANGE).
         * @param written фактично записано байтів
         * @param total очікуваний обсяг, якщо відомий
         */
        fun onProgress(percent: Int?, written: Long, total: Long?)
    }

    /** Підсумок одного завантаження: фактично записаний у output розмір. */
    data class Result(
        val bytesWritten: Long,
        val mimeType: String,
        val format: String,
    )

    private val retrier = retrier ?: HttpRetrier(isCancelled = isCancelled)

    fun download(
        video: PinMedia.Video,
        workDir: File,
        out: OutputStream,
        mode: SaveMode,
        quality: Quality,
        progress: Progress,
    ): Result {
        if (isCancelled()) throw DownloadCancelledException()
        val counting = CountingOutputStream(out)
        val mime = if (mode == SaveMode.AUDIO_ONLY) "audio/mp4" else "video/mp4"
        val format = if (mode == SaveMode.AUDIO_ONLY) "m4a" else "mp4"
        if (!video.hls) {
            downloadProgressive(video, workDir, counting, mode, progress)
        } else {
            downloadHls(video, workDir, counting, mode, quality, progress)
        }
        val total = counting.count
        // Увесь вихід записано — це реальні 100% (без штучних проміжних).
        progress.onProgress(100, total, total.takeIf { it > 0 })
        return Result(total, mime, format)
    }

    private fun downloadProgressive(
        video: PinMedia.Video,
        workDir: File,
        out: CountingOutputStream,
        mode: SaveMode,
        progress: Progress,
    ) {
        if (mode == SaveMode.VIDEO_WITH_AUDIO) {
            // Прямий стрім у кінцевий output: без temp-файлу й без другого читання/копіювання.
            // Безпечно: неповний файл прибирає сервіс (MediaStore/SAF) у разі помилки.
            copyUrl(video.url, out, 0, 80, progress) { out.count }
            return
        }
        val source = File(workDir, "progressive-source.mp4")
        FileOutputStream(source).use { fileOut ->
            copyUrl(video.url, fileOut, 0, 80, progress) { source.length() }
        }
        progress.onProgress(null, source.length(), null)
        val extracted = File(workDir, if (mode == SaveMode.AUDIO_ONLY) "audio-only.m4a" else "video-only.mp4")
        Mp4TrackExtractor.extract(source, extracted, audio = mode == SaveMode.AUDIO_ONLY, isCancelled = isCancelled)
        copyFile(extracted, out, 80, 100, progress)
    }

    private fun downloadHls(
        video: PinMedia.Video,
        workDir: File,
        out: CountingOutputStream,
        mode: SaveMode,
        quality: Quality,
        progress: Progress,
    ) {
        val masterText = getText(video.url)
        val audioRenditions = HlsPlaylist.parseAudioRenditions(masterText, video.url)
        val variants = HlsPlaylist.parseMaster(masterText, video.url)
            .filter { quality.capDimension == 0 || it.qualityDimension in 1..quality.capDimension }
        val best = variants.maxByOrNull { it.bandwidth }
            ?: throw IOException("HLS: немає варіантів якості нижче ${quality.capDimension}p")
        val selectedAudio = best.audioGroup?.let { group ->
            audioRenditions.filter { it.groupId == group }
                .maxByOrNull { (if (it.isDefault) 2 else 0) + (if (it.autoSelect) 1 else 0) }
        }

        if (mode == SaveMode.AUDIO_ONLY) {
            downloadHlsAudioOnly(best, selectedAudio, workDir, out, progress)
            return
        }

        val videoMedia = HlsPlaylist.parseMedia(getText(best.url), best.url)
        if (videoMedia.segments.isEmpty()) throw IOException("HLS: немає відеосегментів")
        requireNotEncrypted(videoMedia)

        if (mode == SaveMode.VIDEO_WITH_AUDIO && best.audioGroup != null &&
            selectedAudio == null && !best.hasAudioCodec
        ) {
            throw IOException("HLS: не знайдено аудіодоріжку групи ${best.audioGroup}")
        }
        val audioMedia = if (mode == SaveMode.VIDEO_WITH_AUDIO && selectedAudio != null) {
            val parsed = HlsPlaylist.parseMedia(getText(selectedAudio.url), selectedAudio.url)
            if (parsed.segments.isEmpty()) throw IOException("HLS: вибрана аудіодоріжка порожня")
            requireNotEncrypted(parsed)
            parsed
        } else {
            null
        }

        val videoExpected = HlsPlaylist.expectedBytes(videoMedia)
        val audioExpected = audioMedia?.let { HlsPlaylist.expectedBytes(it) }
        val totalExpected = if (videoExpected != null && (audioMedia == null || audioExpected != null)) {
            videoExpected + (audioExpected ?: 0L)
        } else {
            null
        }

        val videoFile = File(workDir, "video.m4s")
        var videoBytes = 0L
        downloadToFile(videoMedia, videoFile) { w ->
            videoBytes = w
            emitDownload(progress, w, totalExpected, DOWNLOAD_BUDGET)
        }

        val audioFile = File(workDir, "audio.m4s")
        var audioBytes = 0L
        if (audioMedia != null) {
            val videoDone = videoBytes
            downloadToFile(audioMedia, audioFile) { w ->
                audioBytes = w
                emitDownload(progress, videoDone + w, totalExpected, DOWNLOAD_BUDGET)
            }
        }

        if (audioMedia != null && audioBytes > 0) {
            if (isCancelled()) throw DownloadCancelledException()
            FMp4Muxer(videoFile, audioFile, isCancelled).muxTo(out) { _, written, total ->
                val percent = if (total != null && total > 0) {
                    (DOWNLOAD_BUDGET + written * (100 - DOWNLOAD_BUDGET) / total).toInt()
                        .coerceIn(DOWNLOAD_BUDGET, 100)
                } else {
                    null
                }
                progress.onProgress(percent, written, total)
            }
        } else if (mode == SaveMode.VIDEO_ONLY && best.hasAudioCodec) {
            progress.onProgress(null, videoBytes, null)
            val videoOnly = File(workDir, "video-only.mp4")
            Mp4TrackExtractor.extract(videoFile, videoOnly, audio = false, isCancelled = isCancelled)
            copyFile(videoOnly, out, DOWNLOAD_BUDGET, 100, progress)
        } else {
            copyFile(videoFile, out, DOWNLOAD_BUDGET, 100, progress)
        }
    }

    private fun downloadHlsAudioOnly(
        best: HlsPlaylist.Variant,
        selectedAudio: HlsPlaylist.AudioRendition?,
        workDir: File,
        out: CountingOutputStream,
        progress: Progress,
    ) {
        val audioSource: File = if (selectedAudio != null) {
            val audioMedia = HlsPlaylist.parseMedia(getText(selectedAudio.url), selectedAudio.url)
            if (audioMedia.segments.isEmpty()) throw IOException("HLS: немає аудіосегментів")
            requireNotEncrypted(audioMedia)
            val audioFile = File(workDir, "audio.m4s")
            val expected = HlsPlaylist.expectedBytes(audioMedia)
            downloadToFile(audioMedia, audioFile) { w ->
                emitDownload(progress, w, expected, DOWNLOAD_BUDGET)
            }
            audioFile
        } else {
            if (!best.hasAudioCodec) throw IOException("HLS: вибраний варіант не містить аудіодоріжки")
            val muxedMedia = HlsPlaylist.parseMedia(getText(best.url), best.url)
            if (muxedMedia.segments.isEmpty()) throw IOException("HLS: немає медіасегментів")
            requireNotEncrypted(muxedMedia)
            val muxedFile = File(workDir, "muxed-source.m4s")
            val expected = HlsPlaylist.expectedBytes(muxedMedia)
            downloadToFile(muxedMedia, muxedFile) { w ->
                emitDownload(progress, w, expected, DOWNLOAD_BUDGET)
            }
            muxedFile
        }
        progress.onProgress(null, audioSource.length(), null)
        val audioMp4 = File(workDir, "audio-only.m4a")
        Mp4TrackExtractor.extract(audioSource, audioMp4, audio = true, isCancelled = isCancelled)
        copyFile(audioMp4, out, DOWNLOAD_BUDGET, 100, progress)
    }

    private fun requireNotEncrypted(media: HlsPlaylist.Media) {
        if (media.encrypted) {
            throw IOException("HLS: зашифровані плейлисти (AES) не підтримуються")
        }
    }

    /** Завантажує init + сегменти в temp-файл, повідомляючи прогрес після кожного сегмента. */
    private fun downloadToFile(
        media: HlsPlaylist.Media,
        target: File,
        onProgress: (Long) -> Unit,
    ): Long {
        var written = 0L
        FileOutputStream(target).buffered(1 shl 16).use { rawOut ->
            val counting = CountingOutputStream(rawOut)
            media.init?.let { init ->
                if (isCancelled()) throw DownloadCancelledException()
                written += copyRange(init, counting) { counting.count }
                onProgress(written)
            }
            for (segment in media.segments) {
                if (isCancelled()) throw DownloadCancelledException()
                written += copyRange(segment, counting) { counting.count }
                onProgress(written)
            }
        }
        return written
    }

    private fun copyFile(
        source: File,
        out: OutputStream,
        start: Int,
        end: Int,
        progress: Progress,
    ) {
        val length = source.length().takeIf { it > 0 }
        var written = 0L
        source.inputStream().buffered(1 shl 16).use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                if (isCancelled()) throw DownloadCancelledException()
                val read = input.read(buffer)
                if (read == -1) break
                out.write(buffer, 0, read)
                written += read
                progress.onProgress(scaledPercent(written, length, start, end), written, length)
            }
        }
    }

    private fun emitDownload(progress: Progress, written: Long, expected: Long?, budgetEnd: Int) {
        val percent = expected?.takeIf { it > 0 }?.let {
            (written * budgetEnd / it).toInt().coerceIn(0, budgetEnd)
        }
        progress.onProgress(percent, written, expected)
    }

    private fun copyUrl(
        url: String,
        out: OutputStream,
        start: Int,
        end: Int,
        progress: Progress,
        guard: () -> Long,
    ) {
        retrying(guard) {
            val request = Request.Builder().url(url).header("User-Agent", PinApi.USER_AGENT).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw HttpStatusException(
                        response.code,
                        HttpRetry.parseRetryAfterMs(response.header("Retry-After")),
                        "HTTP ${response.code} для $url",
                    )
                }
                val body = response.body ?: throw NonRetryableException("порожня відповідь для $url")
                val total = body.contentLength().takeIf { it > 0 }
                val source = body.source()
                var written = 0L
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    if (isCancelled()) throw DownloadCancelledException()
                    val read = source.read(buffer)
                    if (read == -1) break
                    out.write(buffer, 0, read)
                    written += read
                    progress.onProgress(scaledPercent(written, total, start, end), written, total)
                }
                if (total != null && written != total) {
                    throw IOException("Обірвано завантаження: $written з $total байтів")
                }
            }
        }
    }

    private fun copyRange(range: HlsPlaylist.Range, out: OutputStream, guard: () -> Long): Long {
        val ranged = range.length >= 0
        return retrying(guard) {
            val requestBuilder = Request.Builder()
                .url(range.uri)
                .header("User-Agent", PinApi.USER_AGENT)
            if (ranged) {
                requestBuilder.header("Range", "bytes=${range.offset}-${range.offset + range.length - 1}")
            }
            client.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    throw HttpStatusException(
                        response.code,
                        HttpRetry.parseRetryAfterMs(response.header("Retry-After")),
                        "HTTP ${response.code} для ${range.uri}",
                    )
                }
                val body = response.body ?: throw NonRetryableException("порожня відповідь для ${range.uri}")
                val source = body.source()
                if (!ranged) {
                    return@retrying copyLimited(source.inputStream(), out, null)
                }

                if (response.code == 206) {
                    val expectedRange = "bytes ${range.offset}-${range.offset + range.length - 1}/"
                    val actualRange = response.header("Content-Range")
                    if (actualRange == null || !actualRange.startsWith(expectedRange)) {
                        throw NonRetryableException(
                            "Range: сервер повернув неочікуваний Content-Range ($actualRange)",
                        )
                    }
                    val copied = copyLimited(source.inputStream(), out, range.length)
                    if (copied != range.length) {
                        throw IOException("Range: очікували ${range.length} байтів, отримали $copied")
                    }
                    return@retrying copied
                }

                // Можливі два види відповіді без 206:
                // 1) сервер віддав саме запрошений шматок без Content-Range
                //    (Content-Length == довжина запиту) — копіюємо як є;
                // 2) сервер проігнорував Range і віддав весь ресурс — ріжемо локально.
                val contentLength = body.contentLength()
                if (contentLength > 0 && contentLength == range.length) {
                    val copied = copyLimited(source.inputStream(), out, range.length)
                    if (copied != range.length) {
                        throw IOException("Range: очікували ${range.length} байтів, отримали $copied")
                    }
                    return@retrying copied
                }
                try {
                    source.skip(range.offset)
                } catch (e: java.io.EOFException) {
                    throw NonRetryableException("Range: ресурс коротший за offset ${range.offset}", e)
                }
                val copied = copyLimited(source.inputStream(), out, range.length)
                if (copied != range.length) {
                    throw IOException("Range: очікували ${range.length} байтів, отримали $copied")
                }
                copied
            }
        }
    }

    private fun copyLimited(input: InputStream, out: OutputStream, limit: Long?): Long {
        val buffer = ByteArray(1 shl 16)
        var copied = 0L
        while (limit == null || copied < limit) {
            if (isCancelled()) throw DownloadCancelledException()
            val want = if (limit == null) buffer.size else minOf(buffer.size.toLong(), limit - copied).toInt()
            val read = input.read(buffer, 0, want)
            if (read == -1) break
            out.write(buffer, 0, read)
            copied += read
        }
        return copied
    }

    /**
     * Повторює спробу лише якщо з моменту її початку в output не записано жодного
     * байта: частково записані дані не можна відкотити, тому такий обрив — фатальний.
     */
    private fun <T> retrying(guard: () -> Long, block: () -> T): T =
        retrier.run(
            attempt = {
                val before = guard()
                try {
                    block()
                } catch (e: Throwable) {
                    if (e !is DownloadCancelledException && guard() > before) {
                        throw NonRetryableException(e.message ?: "обрив під час запису", e)
                    }
                    throw e
                }
            },
        )

    private fun getText(url: String): String = retrier.run(
        attempt = {
            val request = Request.Builder().url(url).header("User-Agent", PinApi.USER_AGENT).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw HttpStatusException(
                        response.code,
                        HttpRetry.parseRetryAfterMs(response.header("Retry-After")),
                        "HTTP ${response.code} для $url",
                    )
                }
                response.body?.string() ?: throw NonRetryableException("порожня відповідь для $url")
            }
        },
    )

    private fun scaledPercent(written: Long, total: Long?, start: Int, end: Int): Int? {
        if (total == null || total <= 0) return null
        val fraction = (written.toDouble() / total).coerceIn(0.0, 1.0)
        return (start + (end - start) * fraction).toInt().coerceIn(start, end)
    }

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            count++
        }

        override fun write(b: ByteArray) {
            delegate.write(b)
            count += b.size
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            count += len
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }

    private companion object {
        const val DOWNLOAD_BUDGET = 80
    }
}

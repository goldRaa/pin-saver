package com.pinsaver

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/** Завантаження відео/звуку піна та запис у вказаний OutputStream. */
class MediaDownloader(private val client: OkHttpClient) {

    fun interface Progress {
        fun onProgress(percent: Int, written: Long, total: Long?)
    }

    fun download(
        video: PinMedia.Video,
        workDir: File,
        out: OutputStream,
        mode: SaveMode,
        quality: Quality,
        progress: Progress,
    ): Long {
        if (!video.hls) {
            val source = File(workDir, "progressive-source.mp4")
            FileOutputStream(source).use { fileOut ->
                copyUrl(video.url, fileOut) { _, written, total ->
                    progress.onProgress(percentOf(written, total), written, total)
                }
            }
            if (mode == SaveMode.VIDEO_WITH_AUDIO) {
                source.inputStream().buffered(1 shl 16).use { it.copyTo(out) }
                return source.length()
            }
            val extracted = File(workDir, if (mode == SaveMode.AUDIO_ONLY) "audio-only.m4a" else "video-only.mp4")
            Mp4TrackExtractor.extract(source, extracted, audio = mode == SaveMode.AUDIO_ONLY)
            val result = extracted.inputStream().buffered(1 shl 16).use { input ->
                input.copyTo(out, 1 shl 16)
            }
            return result
        }

        val masterText = getText(video.url)
        val audioRenditions = HlsPlaylist.parseAudioRenditions(masterText, video.url)
        val variants = HlsPlaylist.parseMaster(masterText, video.url)
            .filter { quality.capDimension == 0 || it.qualityDimension in 1..quality.capDimension }
        val best = variants.maxByOrNull { it.bandwidth }
            ?: throw IOException("HLS: немає варіантів якості нижче ${quality.capDimension}p")

        if (mode == SaveMode.AUDIO_ONLY) {
            val selectedAudio = best.audioGroup?.let { group ->
                audioRenditions.filter { it.groupId == group }
                    .maxByOrNull { (if (it.isDefault) 2 else 0) + (if (it.autoSelect) 1 else 0) }
            }
            val audioSource = if (selectedAudio != null) {
                val audioMedia = HlsPlaylist.parseMedia(getText(selectedAudio.url), selectedAudio.url)
                if (audioMedia.segments.isEmpty()) throw IOException("HLS: немає аудіосегментів")
                val audioFile = File(workDir, "audio.m4s")
                streamSegments(audioMedia, audioFile, progress, 0, 75)
                audioFile
            } else {
                if (!best.hasAudioCodec) throw IOException("HLS: вибраний варіант не містить аудіодоріжки")
                val muxedMedia = HlsPlaylist.parseMedia(getText(best.url), best.url)
                if (muxedMedia.segments.isEmpty()) throw IOException("HLS: немає медіасегментів")
                val muxedFile = File(workDir, "muxed-source.m4s")
                streamSegments(muxedMedia, muxedFile, progress, 0, 75)
                muxedFile
            }
            val audioMp4 = File(workDir, "audio-only.m4a")
            Mp4TrackExtractor.extract(audioSource, audioMp4, audio = true)
            return copyFile(audioMp4, out, progress, 75, 100, audioMp4.length())
        }

        val videoMedia = HlsPlaylist.parseMedia(getText(best.url), best.url)
        if (videoMedia.segments.isEmpty()) throw IOException("HLS: немає відеосегментів")

        val selectedAudio = best.audioGroup?.let { group ->
            audioRenditions.filter { it.groupId == group }
                .maxByOrNull { (if (it.isDefault) 2 else 0) + (if (it.autoSelect) 1 else 0) }
        }
        val audioMedia = if (mode == SaveMode.VIDEO_WITH_AUDIO && selectedAudio != null) {
            HlsPlaylist.parseMedia(getText(selectedAudio.url), selectedAudio.url)
                .takeIf { it.segments.isNotEmpty() }
                ?: throw IOException("HLS: вибрана аудіодоріжка порожня")
        } else {
            null
        }
        if (mode == SaveMode.VIDEO_WITH_AUDIO && best.audioGroup != null &&
            selectedAudio == null && !best.hasAudioCodec
        ) {
            throw IOException("HLS: не знайдено аудіодоріжку групи ${best.audioGroup}")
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
        } else if (mode == SaveMode.VIDEO_ONLY && best.hasAudioCodec) {
            val videoOnly = File(workDir, "video-only.mp4")
            Mp4TrackExtractor.extract(videoFile, videoOnly, audio = false)
            copyFile(videoOnly, out, progress, 80, 100, videoOnly.length())
        } else {
            copyFile(videoFile, out, progress, 80, 100, videoExpected)
        }
        return videoFile.length() + audioBytes
    }

    private fun downloadSegments(
        media: HlsPlaylist.Media,
        target: File,
        grandTotal: Long,
        progress: Progress,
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

    private fun streamSegments(
        media: HlsPlaylist.Media,
        target: File,
        progress: Progress,
        start: Int,
        end: Int,
    ): Long {
        val total = expectedBytes(media).coerceAtLeast(1)
        var written = 0L
        target.outputStream().buffered(1 shl 16).use { out ->
            media.init?.let { written += copyRange(it, out) }
            for (segment in media.segments) written += copyRange(segment, out)
        }
        val percent = (start + (end - start) * written / total).toInt().coerceIn(start, end)
        progress.onProgress(percent, written, total)
        return written
    }

    private fun copyFile(
        source: File,
        out: OutputStream,
        progress: Progress,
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
        val ranged = range.length >= 0
        val requestBuilder = Request.Builder()
            .url(range.uri)
            .header("User-Agent", PinApi.USER_AGENT)
        if (ranged) {
            requestBuilder.header("Range", "bytes=${range.offset}-${range.offset + range.length - 1}")
        }
        client.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} для ${range.uri}")
            val body = response.body ?: throw IOException("порожня відповідь для ${range.uri}")
            val source = body.source()
            if (!ranged) return source.inputStream().use { it.copyTo(out, 1 shl 16) }

            val copied = if (response.code == 206) {
                val expectedRange = "bytes ${range.offset}-${range.offset + range.length - 1}/"
                val actualRange = response.header("Content-Range")
                if (actualRange == null || !actualRange.startsWith(expectedRange)) {
                    throw IOException("Range: сервер повернув неочікуваний Content-Range ($actualRange)")
                }
                source.inputStream().use { it.copyTo(out, 1 shl 16) }
            } else {
                // Можливі два види відповіді без 206:
                // 1) сервер проігнорував Range і віддав весь ресурс → ріжемо локально;
                // 2) сервер віддав саме запрошений шматок, але без Content-Range →
                //    тоді Content-Length дорівнює довжині запиту, копіюємо як є.
                val contentLength = body.contentLength()
                if (contentLength > 0 && contentLength == range.length) {
                    return source.inputStream().use { it.copyTo(out, 1 shl 16) }.also {
                        if (it != range.length) {
                            throw IOException("Range: очікували ${range.length} байтів, отримали $it")
                        }
                    }
                }
                try {
                    source.skip(range.offset)
                } catch (e: java.io.EOFException) {
                    throw IOException("Range: ресурс коротший за offset ${range.offset}", e)
                }
                var left = range.length
                val buffer = ByteArray(1 shl 16)
                var count = 0L
                while (left > 0) {
                    val read = source.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (read == -1) break
                    out.write(buffer, 0, read)
                    count += read
                    left -= read
                }
                count
            }
            if (copied != range.length) {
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

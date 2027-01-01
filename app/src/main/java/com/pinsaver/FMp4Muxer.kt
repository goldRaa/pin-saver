package com.pinsaver

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.OutputStream

/**
 * Зливає fMP4-відео і fMP4-аудіо (HLS init + сегменти) в один MP4 без перекодування.
 *
 * Використовує лише системні API Android: [MediaExtractor] читає обидва потоки,
 * [MediaMuxer] пише один MP4. Тимчасовий файл потрібен, бо MediaMuxer пише у
 * FileDescriptor/шлях, а не в довільний OutputStream.
 *
 * [isCancelled] перевіряється на кожній ітерації копіювання семплів і під час
 * копіювання результату в output: native-виклики не перериваються примусово,
 * але між семплами робота зупиняється і ресурси закриваються у finally.
 */
class FMp4Muxer(
    private val videoFile: File,
    private val audioFile: File,
    private val isCancelled: () -> Boolean = { false },
) {

    /** Колбек прогресу мукса: [percent] рахується від загального обсягу вхідних потоків. */
    fun interface Progress {
        fun onProgress(percent: Int, written: Long, total: Long?)
    }

    fun muxTo(out: OutputStream, progress: Progress? = null) {
        if (isCancelled()) throw DownloadCancelledException()
        val muxed = File(videoFile.parentFile, "muxed.mp4")
        try {
            mux(muxed, progress)
            if (isCancelled()) throw DownloadCancelledException()
            muxed.inputStream().buffered(1 shl 16).use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    if (isCancelled()) throw DownloadCancelledException()
                    val read = input.read(buffer)
                    if (read == -1) break
                    out.write(buffer, 0, read)
                }
            }
        } finally {
            runCatching { muxed.delete() }
        }
    }

    private fun mux(target: File, progress: Progress?) {
        var muxer: MediaMuxer? = null
        val extractors = mutableListOf<TrackSource>()
        var started = false
        try {
            if (isCancelled()) throw DownloadCancelledException()
            val activeMuxer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = activeMuxer
            extractors += TrackSource(videoFile, isVideo = true)
            extractors += TrackSource(audioFile, isVideo = false)

            val tracks = extractors.filter { it.extractor != null }.map {
                val extractor = it.extractor!!
                val index = findTrack(extractor, it.isVideo)
                if (index < 0) throw IllegalStateException(
                    if (it.isVideo) "у відео немає відеодоріжки" else "у аудіо немає аудіодоріжки",
                )
                extractor.selectTrack(index)
                val format = extractor.getTrackFormat(index)
                val outputIndex = activeMuxer.addTrack(format)
                TrackCopy(extractor, outputIndex, it.file.length(), format)
            }
            activeMuxer.start()
            started = true
            copyTracks(activeMuxer, tracks, progress)
        } finally {
            if (started) runCatching { muxer?.stop() }
            muxer?.release()
            extractors.forEach { runCatching { it.extractor?.release() } }
        }
    }

    private fun copyTracks(
        muxer: MediaMuxer,
        tracks: List<TrackCopy>,
        progress: Progress?,
    ) {
        // Адаптивний розмір під фактичні семпли: великі семпли більше не
        // впираються у фіксовані 4 МБ, а пам'ять обмежена зверху.
        val samples = SampleBuffer(SampleBuffer.initialCapacity(tracks.map { it.format }))
        val info = MediaCodec.BufferInfo()
        val totalFinal = tracks.sumOf { it.sourceBytes }
        var written = 0L

        // MediaMuxer вимагає хронологічний порядок запису між доріжками,
        // тому беремо найраніший семпл серед усіх активних джерел.
        while (true) {
            if (isCancelled()) throw DownloadCancelledException()
            val next = tracks.filter { !it.done }.minByOrNull { it.extractor.sampleTime } ?: break
            val extractor = next.extractor
            val time = extractor.sampleTime
            if (time == -1L) {
                next.done = true
                continue
            }
            val size = samples.readSample(extractor)
            if (size < 0) {
                next.done = true
                continue
            }
            info.offset = 0
            info.size = size
            info.presentationTimeUs = time
            info.flags = extractor.sampleFlags
            muxer.writeSampleData(next.outputIndex, samples.buffer, info)
            extractor.advance()
            written += size
            progress?.onProgress(
                if (totalFinal > 0) (written * 100 / totalFinal).toInt().coerceIn(0, 100) else 0,
                written,
                totalFinal.takeIf { it > 0 },
            )
        }
    }

    private fun findTrack(extractor: MediaExtractor, isVideo: Boolean): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (isVideo && mime.startsWith("video/")) return i
            if (!isVideo && mime.startsWith("audio/")) return i
        }
        return -1
    }

    private class TrackSource(val file: File, val isVideo: Boolean) {
        val extractor: MediaExtractor? = if (file.length() > 0) {
            MediaExtractor().also { source ->
                try {
                    source.setDataSource(file.absolutePath)
                } catch (e: Exception) {
                    source.release()
                    throw e
                }
            }
        } else {
            null
        }
    }

    private class TrackCopy(
        val extractor: MediaExtractor,
        val outputIndex: Int,
        val sourceBytes: Long,
        val format: MediaFormat,
    ) {
        var done = false
    }
}

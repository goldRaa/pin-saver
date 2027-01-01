package com.pinsaver

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException

/** Copies one encoded MP4 track into a standalone MP4/M4A container without re-encoding. */
internal object Mp4TrackExtractor {
    fun extract(input: File, output: File, audio: Boolean) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            extractor.setDataSource(input.absolutePath)
            val prefix = if (audio) "audio/" else "video/"
            val track = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
            } ?: throw IOException("MP4: ${if (audio) "аудіо" else "відео"}доріжку не знайдено")

            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outputTrack = muxer.addTrack(format)
            muxer.start()
            started = true

            val samples = SampleBuffer(SampleBuffer.initialCapacity(listOf(format)))
            val info = MediaCodec.BufferInfo()
            while (true) {
                val size = samples.readSample(extractor)
                if (size < 0) break
                info.offset = 0
                info.size = size
                info.presentationTimeUs = extractor.sampleTime
                info.flags = extractor.sampleFlags
                muxer.writeSampleData(outputTrack, samples.buffer, info)
                extractor.advance()
            }
        } finally {
            if (started) runCatching { muxer?.stop() }
            muxer?.release()
            extractor.release()
            if (!started || !output.exists() || output.length() == 0L) output.delete()
        }
    }
}

package com.pinsaver

import android.media.MediaExtractor
import android.media.MediaFormat
import java.nio.ByteBuffer

/**
 * Адаптивний буфер для readSampleData: розмір підбирається за
 * KEY_MAX_INPUT_SIZE усіх доріжок і за фактичним розміром семплу (API 28+),
 * ріст обмежений [MAX_BYTES], щоб не виділити неконтрольовану пам'ять.
 * Буфер перевикористовується між семплами (без повторних allocation).
 */
internal class SampleBuffer(initialCapacity: Int = MIN_BYTES) {
    var buffer: ByteBuffer = ByteBuffer.allocate(initialCapacity.coerceIn(MIN_BYTES, MAX_BYTES))
        private set

    val capacity: Int get() = buffer.capacity()

    fun ensure(required: Int): Boolean {
        if (required <= capacity) return true
        if (required > MAX_BYTES) return false
        var next = capacity
        while (next < required) {
            next = next shl 1
            if (next <= 0 || next > MAX_BYTES) {
                next = MAX_BYTES
                break
            }
        }
        buffer = ByteBuffer.allocate(next)
        return true
    }

    /**
     * Читає семпл, за потреби збільшуючи буфер. Повертає розмір або -1 у кінці.
     * Якщо семпл більший за [MAX_BYTES] — кидає IOException.
     */
    fun readSample(extractor: MediaExtractor): Int {
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            val sampleSize = runCatching { extractor.sampleSize }.getOrDefault(0L)
            if (sampleSize > MAX_BYTES) {
                throw java.io.IOException("семпл $sampleSize байтів перевищує ліміт буфера $MAX_BYTES")
            }
            if (sampleSize > 0 && !ensure(sampleSize.toInt())) {
                throw java.io.IOException("семпл $sampleSize байтів перевищує ліміт буфера $MAX_BYTES")
            }
        }
        while (true) {
            buffer.clear()
            val size = try {
                extractor.readSampleData(buffer, 0)
            } catch (e: Exception) {
                // Деякі реалізації кидають виняток, якщо буфер замалий: пробуємо більший.
                if (!ensure(capacity * 2)) throw e
                continue
            }
            if (size < 0) return -1
            return size
        }
    }

    companion object {
        const val MIN_BYTES = 256 * 1024
        const val MAX_BYTES = 64 * 1024 * 1024

        /** Початковий розмір з урахуванням KEY_MAX_INPUT_SIZE доріжок. */
        fun initialCapacity(formats: List<MediaFormat>): Int {
            var max = MIN_BYTES
            for (format in formats) {
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    val declared = runCatching { format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(0)
                    if (declared > max) max = declared
                }
            }
            return max.coerceAtMost(MAX_BYTES)
        }
    }
}

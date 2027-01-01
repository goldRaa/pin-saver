package com.pinsaver

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import java.util.concurrent.Executors

/**
 * Ліниве завантаження thumbnail'ів із ЛОКАЛЬНОГО файла (без мережі):
 * API 29+ — ContentResolver.loadThumbnail, 26–28 — MediaMetadataRetriever.
 * Кеш в пам'яті (LruCache), робота в одному фоновому потоці.
 */
internal class ThumbnailLoader(private val context: Context) {
    private val cache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pinsaver-thumbs").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    fun load(uriString: String, target: ImageView) {
        target.tag = uriString
        cache.get(uriString)?.let {
            target.setImageBitmap(it)
            return
        }
        target.setImageResource(R.drawable.ic_stat_download)
        executor.execute {
            val bitmap = loadBitmap(uriString) ?: return@execute
            cache.put(uriString, bitmap)
            main.post {
                if (target.tag == uriString) target.setImageBitmap(bitmap)
            }
        }
    }

    private fun loadBitmap(uriString: String): Bitmap? = runCatching {
        val uri = Uri.parse(uriString)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.contentResolver.loadThumbnail(uri, Size(128, 128), null)
        } else {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 128, 128)
                } else {
                    retriever.frameAtTime
                }
            } finally {
                runCatching { retriever.release() }
            }
        }
    }.getOrNull()

    fun clear() {
        cache.evictAll()
        executor.shutdownNow()
    }
}

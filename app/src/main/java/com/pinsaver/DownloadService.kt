package com.pinsaver

import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Foreground-сервіс, що качає відео у фоні й показує прогрес у нотифікації.
 * Після завершення прогрес-сповіщення зникає, а фінальне пропонує «Відкрити».
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadMutex = Mutex()
    private val activeRequests = AtomicInteger(0)
    private val requestLock = Any()
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val pinUrl = intent?.getStringExtra(EXTRA_PIN_URL)
        if (pinUrl == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        synchronized(requestLock) {
            activeRequests.incrementAndGet()
            startForegroundWithNotification()
        }
        scope.launch {
            try {
                downloadMutex.withLock { runDownload(pinUrl) }
            } finally {
                synchronized(requestLock) {
                    if (activeRequests.decrementAndGet() == 0) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf(startId)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runDownload(pinUrl: String) {
        var workDir: File? = null
        try {
            notifyProgress(getString(R.string.notif_preparing))
            val settings = SettingsStore.get(this)

            if (settings.wifiOnly && !isUnmeteredNetwork()) {
                notifyDone(getString(R.string.toast_wifi_only), null)
                return
            }

            val resolvedUrl = resolveShortLink(pinUrl)
            val pinId = PinLinkParser.pinIdFrom(resolvedUrl)
                ?: throw IOException("немає id піна в $resolvedUrl")

            val media = PinApi(client).fetch(pinId, settings.quality)
            if (media !is PinMedia.Video) {
                notifyDone(getString(R.string.toast_not_video), null)
                return
            }

            workDir = File(cacheDir, "download-${UUID.randomUUID()}").apply { mkdirs() }
            val audioOnly = settings.mode == SaveMode.AUDIO_ONLY
            val fileName = buildFileName(media, audioOnly)
            val downloader = MediaDownloader(client)

            var lastNotifyAt = 0L
            var lastPercent = -1
            var lastWritten = 0L
            val throttled: MediaDownloader.Progress = MediaDownloader.Progress { percent, written, total ->
                lastWritten = written
                val now = android.os.SystemClock.elapsedRealtime()
                if (percent != lastPercent && now - lastNotifyAt >= NOTIFY_INTERVAL_MS) {
                    lastNotifyAt = now
                    lastPercent = percent
                    notifyProgress(progressText(written, total), percent)
                }
            }

            val savedUri = if (settings.folderUri != null) {
                saveToFolder(settings.folderUri, media, settings.mode, audioOnly, fileName, downloader, workDir, throttled)
            } else {
                saveToMediaStore(media, settings.mode, audioOnly, fileName, downloader, workDir, throttled)
            }

            HistoryStore(this).add(
                HistoryEntry(
                    pinId = media.pinId,
                    title = media.title,
                    fileName = fileName,
                    uri = savedUri.toString(),
                    timeMillis = System.currentTimeMillis(),
                    mode = settings.mode,
                    sizeBytes = lastWritten,
                ),
            )

            notifyDone(getString(R.string.notif_done), savedUri)
            toast(getString(R.string.toast_saved))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            notifyDone(getString(R.string.notif_failed), null)
            toast(getString(R.string.toast_failed, e.message ?: e.javaClass.simpleName))
        } finally {
            runCatching { workDir?.deleteRecursively() }
        }
    }

    private fun resolveShortLink(url: String): String {
        if (!PinLinkParser.isShortLink(url)) return url
        val request = okhttp3.Request.Builder().url(url).head()
            .header("User-Agent", PinApi.USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            val finalUrl = response.request.url.toString()
            if (PinLinkParser.pinIdFrom(finalUrl) != null) return finalUrl
        }
        val get = okhttp3.Request.Builder().url(url)
            .header("User-Agent", PinApi.USER_AGENT).build()
        client.newCall(get).execute().use { r ->
            return r.request.url.toString()
        }
    }

    private fun buildFileName(video: PinMedia.Video, audioOnly: Boolean): String {
        val base = video.title
            .replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(80)
            .ifBlank { "pinterest-${video.pinId}" }
        return if (audioOnly) "$base.m4a" else "$base.mp4"
    }

    /** Збереження у SAF-теку, яку обрав користувач ( Movies/PinSaver за замовчуванням). */
    private fun saveToFolder(
        folderUri: String,
        media: PinMedia.Video,
        mode: SaveMode,
        audioOnly: Boolean,
        fileName: String,
        downloader: MediaDownloader,
        workDir: File,
        progress: MediaDownloader.Progress,
    ): Uri {
        val mime = if (audioOnly) "audio/mp4" else "video/mp4"
        val treeUri = Uri.parse(folderUri)
        val parentDocumentUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            android.provider.DocumentsContract.getTreeDocumentId(treeUri),
        )
        val docUri = android.provider.DocumentsContract.createDocument(
            contentResolver,
            parentDocumentUri,
            mime,
            fileName,
        ) ?: throw IOException("не вдалося створити файл у обраній теці")
        try {
            contentResolver.openOutputStream(docUri)?.use { out ->
                downloader.download(media, workDir, out, mode, qualityFor(mode), progress)
            } ?: throw IOException("не вдалося відкрити $docUri")
            return docUri
        } catch (e: Exception) {
            runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, docUri) }
            throw e
        }
    }

    private fun qualityFor(mode: SaveMode): Quality = SettingsStore.get(this).quality

    /**
     * Пише в `Movies/PinSaver` (аудіо — `Music/PinSaver`) через MediaStore.
     * API 29+ — без дозволів; на 26–28 потрібен WRITE_EXTERNAL_STORAGE.
     */
    private fun saveToMediaStore(
        media: PinMedia.Video,
        mode: SaveMode,
        audioOnly: Boolean,
        fileName: String,
        downloader: MediaDownloader,
        workDir: File,
        progress: MediaDownloader.Progress,
    ): Uri {
        val resolver = contentResolver
        val directory = if (audioOnly) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
        val mime = if (audioOnly) "audio/mp4" else "video/mp4"
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (audioOnly) {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
        } else if (audioOnly) {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$directory/PinSaver")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            } else {
                val folder = File(
                    Environment.getExternalStoragePublicDirectory(directory),
                    "PinSaver",
                )
                if (!folder.exists() && !folder.mkdirs()) {
                    throw IOException("не вдалося створити теку ${folder.absolutePath}")
                }
                put(MediaStore.MediaColumns.DATA, File(folder, fileName).absolutePath)
            }
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore відмовив")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                downloader.download(media, workDir, out, mode, qualityFor(mode), progress)
            } ?: throw IOException("не вдалося відкрити $uri")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val completed = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(uri, completed, null, null)
            }
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private fun isUnmeteredNetwork(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun progressText(written: Long, total: Long?): String {
        val mb = written / (1024.0 * 1024.0)
        return if (total != null && total > 0) {
            val totalMb = total / (1024.0 * 1024.0)
            String.format(java.util.Locale.US, "%.1f / %.1f MB", mb, totalMb)
        } else {
            String.format(java.util.Locale.US, "%.1f MB", mb)
        }
    }

    // ---- Нотифікації ----

    private val notificationManager by lazy { NotificationManagerCompat.from(this) }

    private fun ensureChannel() {
        val channel = NotificationChannelCompat.Builder(
            CHANNEL_ID,
            NotificationManagerCompat.IMPORTANCE_LOW,
        ).setName(getString(R.string.channel_downloads)).build()
        notificationManager.createNotificationChannel(channel)
    }

    private fun startForegroundWithNotification() {
        ensureChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(getString(R.string.notif_downloading))
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun notifyProgress(text: String, percent: Int? = null) {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(getString(R.string.notif_downloading))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (percent != null) {
            builder.setProgress(100, percent, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        notificationManager.notify(NOTIFICATION_ID, builder.build())
    }

    /**
     * Фінальне сповіщення. Спершу знімаємо прогрес-нотифікацію (вона була
     * foreground-ною й `ongoing` — без cancel() лишалась би в треї на 95%),
     * потім публікуємо результат із кнопкою «Відкрити», якщо є файл.
     */
    private fun notifyDone(text: String, savedUri: Uri?) {
        notificationManager.cancel(NOTIFICATION_ID)
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(text)
            .setAutoCancel(true)
        if (savedUri != null) {
            builder.setContentIntent(openFileIntent(savedUri))
            builder.addAction(
                R.drawable.ic_stat_download,
                getString(R.string.notif_action_open),
                openFileIntent(savedUri),
            )
        }
        notificationManager.notify(RESULT_NOTIFICATION_ID, builder.build())
    }

    private fun openFileIntent(uri: Uri): android.app.PendingIntent {
        val view = Intent(Intent.ACTION_VIEW, uri)
        view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return android.app.PendingIntent.getActivity(
            this,
            0,
            view,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun toast(message: String) {
        android.os.Handler(mainLooper).post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "downloads"
        private const val NOTIFICATION_ID = 1
        private const val RESULT_NOTIFICATION_ID = 2
        private const val NOTIFY_INTERVAL_MS = 250L
        private const val EXTRA_PIN_URL = "pin_url"

        fun start(context: Context, pinUrl: String) {
            val intent = Intent(context, DownloadService::class.java)
                .putExtra(EXTRA_PIN_URL, pinUrl)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}

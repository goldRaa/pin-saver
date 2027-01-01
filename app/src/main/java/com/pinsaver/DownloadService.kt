package com.pinsaver

import android.app.Notification
import android.app.PendingIntent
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
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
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
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground-сервіс, що качає відео у фоні й показує прогрес у нотифікації.
 * Параметри кожного завдання приходять незмінним [DownloadConfig] через Intent;
 * глобальні налаштування під час виконання не перечитуються.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadMutex = Mutex()
    private val activeRequests = AtomicInteger(0)
    private val requestLock = Any()
    private val registry = JobRegistry()
    private val activeWorkDirs: MutableSet<File> = Collections.synchronizedSet(HashSet())
    private val resultIdSeq = AtomicInteger(0)
    @Volatile private var lastStartId = 0

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    override fun onCreate() {
        super.onCreate()
        // Після аварійного завершення процесу в cacheDir могли лишитись
        // недописані download-* директорії. Активних завдань у новому
        // екземплярі сервісу ще немає, тому прибираємо всі старі.
        TempFiles.cleanupStale(cacheDir, maxAgeMs = 0L, exclude = activeWorkDirs.toSet())
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CANCEL) {
            intent.getStringExtra(EXTRA_JOB_ID)?.let { jobId ->
                if (registry.cancel(jobId) && registry.activeJobId() == jobId) {
                    // Активне завантаження читає мережу синхронно — перериваємо виклики;
                    // downloader побачить registry.isCancelled і завершиться як скасоване.
                    client.dispatcher.cancelAll()
                }
            }
            if (activeRequests.get() == 0) stopSelf(startId)
            return START_NOT_STICKY
        }

        val pinUrl = intent?.getStringExtra(EXTRA_PIN_URL)
        if (pinUrl == null || intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val config = DownloadConfig.readFrom(intent)
        val jobId = intent.getStringExtra(EXTRA_JOB_ID) ?: UUID.randomUUID().toString()

        var rejected: JobRegistry.AddResult? = null
        synchronized(requestLock) {
            val outcome = registry.add(jobId, pinUrl)
            if (outcome == JobRegistry.AddResult.ADDED) {
                activeRequests.incrementAndGet()
                if (activeRequests.get() == 1) {
                    startForegroundWithNotification()
                } else {
                    ensureChannel()
                }
            } else {
                rejected = outcome
                if (activeRequests.get() == 0) {
                    // Контракт startForegroundService: навіть відхилений запит має
                    // виконати startForeground, інакше система вб'є сервіс.
                    startForegroundWithNotification()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                }
            }
        }
        val rejection = rejected
        if (rejection != null) {
            val message = if (rejection == JobRegistry.AddResult.DUPLICATE) {
                getString(R.string.toast_already_queued)
            } else {
                getString(R.string.toast_queue_full)
            }
            toast(message)
            return START_NOT_STICKY
        }

        scope.launch {
            try {
                downloadMutex.withLock {
                    if (registry.isCancelled(jobId)) return@withLock
                    registry.markRunning(jobId)
                    runDownload(jobId, pinUrl, config)
                }
            } finally {
                registry.finish(jobId)
                synchronized(requestLock) {
                    if (activeRequests.decrementAndGet() == 0) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf(lastStartId)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        client.dispatcher.cancelAll()
        super.onDestroy()
    }

    private fun isUnmeteredNetwork(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private data class Saved(
        val uri: Uri,
        val sizeBytes: Long,
        val inspection: MediaInspection,
    )

    private suspend fun runDownload(jobId: String, pinUrl: String, config: DownloadConfig) {
        var workDir: File? = null
        var mediaTitle: String? = null
        var stage = "prepare"
        try {
            notifyProgress(
                jobId = jobId,
                title = getString(R.string.notif_downloading),
                text = getString(R.string.notif_preparing),
                indeterminate = true,
            )
            if (config.wifiOnly && !isUnmeteredNetwork()) {
                notifyDone(getString(R.string.toast_wifi_only), null, null)
                return
            }

            stage = "resolve"
            val resolvedUrl = LinkResolver.resolve(client, pinUrl, isCancelled = { registry.isCancelled(jobId) })
            val pinId = PinLinkParser.pinIdFrom(resolvedUrl)
                ?: throw IOException("немає id піна в $resolvedUrl")
            if (registry.isCancelled(jobId)) throw DownloadCancelledException()

            stage = "api"
            val media = PinApi(client).fetch(pinId, config.quality)
            if (media !is PinMedia.Video) {
                notifyDone(getString(R.string.toast_not_video), null, null)
                return
            }
            mediaTitle = media.title.ifBlank { getString(R.string.notif_downloading) }

            stage = "download"
            val dir = File(cacheDir, "${TempFiles.DOWNLOAD_PREFIX}${UUID.randomUUID()}").apply { mkdirs() }
            workDir = dir
            activeWorkDirs.add(dir)
            val audioOnly = config.mode == SaveMode.AUDIO_ONLY
            val fileName = buildFileName(media, audioOnly)
            val downloader = MediaDownloader(client, isCancelled = { registry.isCancelled(jobId) })
            val tracker = ProgressTracker()
            val throttled = MediaDownloader.Progress { percent, written, total ->
                val update = tracker.update(percent, written, total) ?: return@Progress
                notifyProgress(
                    jobId = jobId,
                    title = mediaTitle ?: getString(R.string.notif_downloading),
                    text = update.text,
                    percent = update.percent,
                    indeterminate = update.percent == null,
                )
            }
            stage = if (config.folderUri != null) "save-saf" else "save-mediastore"
            val saved = if (config.folderUri != null) {
                saveToFolder(config, media, fileName, audioOnly, downloader, dir, throttled)
            } else {
                saveToMediaStore(config, media, fileName, audioOnly, downloader, dir, throttled)
            }

            stage = "history"
            HistoryStore(this).add(
                HistoryEntry(
                    pinId = media.pinId,
                    title = media.title,
                    fileName = fileName,
                    uri = saved.uri.toString(),
                    timeMillis = System.currentTimeMillis(),
                    mode = config.mode,
                    sizeBytes = saved.sizeBytes,
                    durationMs = saved.inspection.durationUs?.let { it / 1000L } ?: 0L,
                    width = saved.inspection.width ?: 0,
                    height = saved.inspection.height ?: 0,
                    sourceUrl = PinLinkParser.canonicalPinUrl(media.pinId),
                ),
            )
            notifyDone(getString(R.string.notif_done), media.title, saved.uri)
            toast(getString(R.string.toast_saved))
        } catch (e: DownloadCancelledException) {
            notifyDone(getString(R.string.notif_cancelled), mediaTitle, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Diagnostics.record(this, stage, e, "${config.mode.name}/${config.quality.name}")
            notifyDone(getString(R.string.notif_failed), e.message ?: e.javaClass.simpleName, null)
            toast(getString(R.string.toast_failed, e.message ?: e.javaClass.simpleName))
        } finally {
            workDir?.let {
                activeWorkDirs.remove(it)
                runCatching { it.deleteRecursively() }
            }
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

    /** Збереження в SAF-теку, обирану користувачем. */
    private fun saveToFolder(
        config: DownloadConfig,
        media: PinMedia.Video,
        fileName: String,
        audioOnly: Boolean,
        downloader: MediaDownloader,
        workDir: File,
        progress: MediaDownloader.Progress,
    ): Saved {
        val folderUri = config.folderUri ?: throw IOException("теку для збереження не вибрано")
        val mime = if (audioOnly) "audio/mp4" else "video/mp4"
        val treeUri = Uri.parse(folderUri)
        val parentDocumentUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        val docUri = DocumentsContract.createDocument(contentResolver, parentDocumentUri, mime, fileName)
            ?: throw IOException("не вдалося створити файл у обраній теці")
        try {
            var result: MediaDownloader.Result? = null
            contentResolver.openOutputStream(docUri)?.use { out ->
                result = downloader.download(media, workDir, out, config.mode, config.quality, progress)
            } ?: throw IOException("не вдалося відкрити $docUri")
            val download = result ?: throw IOException("завантаження не повернуло результат")
            if (download.bytesWritten <= 0) throw IOException("записано 0 байтів")
            val inspection = MediaValidator.requireValid(this, docUri, config.mode)
            val size = SavedFiles.querySize(this, docUri)?.takeIf { it > 0 } ?: download.bytesWritten
            return Saved(docUri, size, inspection)
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(contentResolver, docUri) }
            throw e
        }
    }

    /**
     * Пише в `Movies/PinSaver` (аудіо — `Music/PinSaver`) через MediaStore.
     * API 29+ — без дозволів; на 26–28 потрібен WRITE_EXTERNAL_STORAGE.
     */
    private fun saveToMediaStore(
        config: DownloadConfig,
        media: PinMedia.Video,
        fileName: String,
        audioOnly: Boolean,
        downloader: MediaDownloader,
        workDir: File,
        progress: MediaDownloader.Progress,
    ): Saved {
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
                val folder = File(Environment.getExternalStoragePublicDirectory(directory), "PinSaver")
                if (!folder.exists() && !folder.mkdirs()) {
                    throw IOException("не вдалося створити теку ${folder.absolutePath}")
                }
                put(MediaStore.MediaColumns.DATA, File(folder, fileName).absolutePath)
            }
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore відмовив")
        try {
            var result: MediaDownloader.Result? = null
            resolver.openOutputStream(uri)?.use { out ->
                result = downloader.download(media, workDir, out, config.mode, config.quality, progress)
            } ?: throw IOException("не вдалося відкрити $uri")
            val download = result ?: throw IOException("завантаження не повернуло результат")
            if (download.bytesWritten <= 0) throw IOException("записано 0 байтів")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null,
                )
            }
            val inspection = MediaValidator.requireValid(this, uri, config.mode)
            val size = SavedFiles.querySize(this, uri)?.takeIf { it > 0 } ?: download.bytesWritten
            return Saved(uri, size, inspection)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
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
        val notification = buildProgressNotification(
            title = getString(R.string.notif_downloading),
            text = getString(R.string.notif_preparing),
            percent = null,
            indeterminate = true,
            jobId = null,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NotificationIds.FOREGROUND_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NotificationIds.FOREGROUND_ID, notification)
        }
    }

    private fun buildProgressNotification(
        title: String,
        text: String?,
        percent: Int?,
        indeterminate: Boolean,
        jobId: String?,
    ): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (!text.isNullOrBlank()) builder.setContentText(text)
        if (indeterminate || percent == null) {
            builder.setProgress(0, 0, true)
        } else {
            builder.setProgress(100, percent.coerceIn(0, 100), false)
        }
        if (jobId != null) {
            builder.addAction(
                R.drawable.ic_stat_download,
                getString(R.string.notif_action_cancel),
                cancelPendingIntent(jobId),
            )
        }
        return builder.build()
    }

    private fun notifyProgress(
        jobId: String,
        title: String,
        text: String?,
        percent: Int? = null,
        indeterminate: Boolean = true,
    ) {
        val cancelId = if (registry.isCancelled(jobId)) null else jobId
        val notification = buildProgressNotification(title, text, percent, indeterminate, cancelId)
        notificationManager.notify(NotificationIds.FOREGROUND_ID, notification)
    }

    /**
     * Фінальне сповіщення. Кожне завершене завдання отримує ВЛАСНИЙ ID, тому
     * незалежні результати (кілька Share Intent) не перезаписують один одного.
     * Прогресову нотифікацію прибирає stopForeground/наступний job.
     */
    private fun notifyDone(title: String, text: String?, savedUri: Uri?) {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
        if (!text.isNullOrBlank()) builder.setContentText(text)
        if (savedUri != null) {
            builder.setContentIntent(openFileIntent(savedUri))
            builder.addAction(
                R.drawable.ic_stat_download,
                getString(R.string.notif_action_open),
                openFileIntent(savedUri),
            )
        }
        notificationManager.notify(NotificationIds.resultId(resultIdSeq.getAndIncrement()), builder.build())
    }

    private fun cancelPendingIntent(jobId: String): PendingIntent {
        val intent = Intent(this, DownloadService::class.java)
            .setAction(ACTION_CANCEL)
            .putExtra(EXTRA_JOB_ID, jobId)
        return PendingIntent.getService(
            this,
            jobId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun openFileIntent(uri: Uri): PendingIntent {
        val view = Intent(Intent.ACTION_VIEW, uri)
        view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            this,
            uri.hashCode(),
            view,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun toast(message: String) {
        android.os.Handler(mainLooper).post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    /** Тротлінг прогресу + оцінка швидкості/ETA лише коли даних достатньо. */
    private class ProgressTracker {
        data class Update(val percent: Int?, val text: String)

        private var startedAt = 0L
        private var lastSampleAt = 0L
        private var lastSampleBytes = 0L
        private var speedBps = 0.0
        private var lastNotifyAt = 0L

        fun update(percent: Int?, written: Long, total: Long?): Update? {
            val now = SystemClock.elapsedRealtime()
            if (startedAt == 0L) {
                startedAt = now
                lastSampleAt = now
                lastSampleBytes = written
            }
            if (now - lastSampleAt >= 1000L) {
                val dt = (now - lastSampleAt) / 1000.0
                if (dt > 0 && written >= lastSampleBytes) {
                    val instant = (written - lastSampleBytes) / dt
                    speedBps = if (speedBps <= 0.0) instant else speedBps * 0.7 + instant * 0.3
                }
                lastSampleAt = now
                lastSampleBytes = written
            }
            val elapsed = now - lastNotifyAt
            if (lastNotifyAt != 0L && elapsed < NOTIFY_INTERVAL_MS) return null
            lastNotifyAt = now
            return Update(percent, format(now, written, total))
        }

        private fun format(now: Long, written: Long, total: Long?): String {
            val mb = written / (1024.0 * 1024.0)
            if (total == null || total <= 0) {
                return String.format(Locale.US, "%.1f MB", mb)
            }
            val totalMb = total / (1024.0 * 1024.0)
            val elapsedSec = (now - startedAt) / 1000.0
            val enoughData = elapsedSec >= 2.0 && speedBps >= 64 * 1024
            return if (enoughData) {
                val speedMb = speedBps / (1024.0 * 1024.0)
                val etaSec = ((total - written).coerceAtLeast(0L) / speedBps).toLong()
                String.format(Locale.US, "%.1f / %.1f MB · %.1f MB/s · ≈%ds", mb, totalMb, speedMb, etaSec)
            } else {
                String.format(Locale.US, "%.1f / %.1f MB", mb, totalMb)
            }
        }

        private companion object {
            const val NOTIFY_INTERVAL_MS = 250L
        }
    }

    companion object {
        private const val CHANNEL_ID = "downloads"
        private const val EXTRA_PIN_URL = "pin_url"
        private const val EXTRA_JOB_ID = "job_id"
        private const val ACTION_CANCEL = "com.pinsaver.action.CANCEL"

        fun start(context: Context, pinUrl: String, config: DownloadConfig) {
            val intent = Intent(context, DownloadService::class.java)
                .putExtra(EXTRA_PIN_URL, pinUrl)
                .putExtra(EXTRA_JOB_ID, UUID.randomUUID().toString())
            config.writeTo(intent)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}

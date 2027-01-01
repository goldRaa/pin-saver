package com.pinsaver

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.IOException
import java.io.OutputStream

/**
 * Файл, який уже записано й перевірено, але ще НЕ опубліковано для користувача.
 *
 * [publish] — незворотна точка появи файла у галереї/теці (для MediaStore це
 * IS_PENDING = 0). Викликається лише після перевірки цілісності та рішення
 * commit-точки ([JobRegistry.tryCommit]). [discard] видаляє незавершений запис.
 */
interface PendingSave {
    val uri: Uri
    val sizeBytes: Long
    val inspection: MediaInspection
    /** Повертає true, якщо файл тепер видимий користувачу. */
    fun publish(): Boolean
    /** Видаляє незавершений запис (ідемпотентно). */
    fun discard()
}

/**
 * Атомарний протокол публікації, відокремлений від Android API (тестується
 * на JVM з фейковим сховищем через [PendingPublisher]).
 *
 * Порядок: insert (прихований) → write → close → розмір → перевірка
 * цілісності → перевірка скасування → повернення [Published]. Видимим файл
 * стає лише в [Published.publish] (IS_PENDING = 0). Будь-яка помилка або
 * скасування до publish видаляє запис.
 */
class PendingPublisher<ID>(
    private val pendingSupported: Boolean,
    private val insert: (pending: Boolean) -> ID?,
    private val openOutput: (ID) -> OutputStream?,
    private val querySize: (ID) -> Long?,
    private val validate: (ID) -> MediaInspection,
    private val makeVisible: (ID) -> Boolean,
    private val delete: (ID) -> Unit,
) {
    class Published<ID> internal constructor(
        val id: ID,
        val sizeBytes: Long,
        val inspection: MediaInspection,
        private val makeVisible: (ID) -> Boolean,
        private val delete: (ID) -> Unit,
    ) {
        @Volatile private var discarded = false
        @Volatile private var visible = false

        /** Точка публікації: після true файл видимий і [discard] уже не діє. */
        fun publish(): Boolean {
            if (discarded) return false
            if (visible) return true
            if (!makeVisible(id)) return false
            visible = true
            return true
        }

        /** Видаляє неопублікований запис; після [publish] — no-op. */
        fun discard() {
            if (discarded || visible) return
            discarded = true
            runCatching { delete(id) }
        }
    }

    fun save(
        isCancelled: () -> Boolean,
        write: (OutputStream) -> Long,
    ): Published<ID> {
        if (isCancelled()) throw DownloadCancelledException()
        val id = insert(pendingSupported) ?: throw IOException("MediaStore відмовив")
        try {
            if (isCancelled()) throw DownloadCancelledException()
            var written = 0L
            openOutput(id)?.use { out -> written = write(out) }
                ?: throw IOException("не вдалося відкрити запис")
            if (written <= 0) throw IOException("записано 0 байтів")
            if (isCancelled()) throw DownloadCancelledException()
            val size = querySize(id)?.takeIf { it > 0 } ?: written
            val inspection = validate(id)
            if (isCancelled()) throw DownloadCancelledException()
            return Published(id, size, inspection, makeVisible, delete)
        } catch (e: Throwable) {
            runCatching { delete(id) }
            throw e
        }
    }
}

/**
 * Запис у MediaStore з правильною атомарністю:
 * insert (IS_PENDING=1) → write → close → size → validate → publish
 * (IS_PENDING=0). Будь-яка помилка/скасування до publish видаляє entry.
 */
class MediaStoreSaver(
    private val resolver: ContentResolver,
    private val collection: Uri,
    private val pendingSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
    private val querySize: (Uri) -> Long?,
    private val validate: (Uri) -> MediaInspection,
) {
    fun save(
        values: ContentValues,
        isCancelled: () -> Boolean,
        write: (OutputStream) -> MediaDownloader.Result,
    ): PendingSave {
        var result: MediaDownloader.Result? = null
        val publisher = PendingPublisher<Uri>(
            pendingSupported = pendingSupported,
            insert = { pending ->
                val insertValues = ContentValues(values)
                if (pending) insertValues.put(MediaStore.MediaColumns.IS_PENDING, 1)
                resolver.insert(collection, insertValues)
            },
            openOutput = { uri -> resolver.openOutputStream(uri) },
            querySize = querySize,
            validate = validate,
            makeVisible = { uri ->
                if (!pendingSupported) {
                    true
                } else {
                    resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                        null,
                        null,
                    ) > 0
                }
            },
            delete = { uri -> resolver.delete(uri, null, null) },
        )
        val published = publisher.save(isCancelled) { out ->
            val r = write(out)
            result = r
            r.bytesWritten
        }
        return object : PendingSave {
            override val uri: Uri = published.id
            override val sizeBytes: Long = published.sizeBytes
            override val inspection: MediaInspection = published.inspection
            override fun publish(): Boolean = published.publish()
            override fun discard() = published.discard()
        }
    }
}

/**
 * SAF не має аналога MediaStore.IS_PENDING. Тому файл записується під
 * унікальною staging-назвою, перевіряється, а в commit-точці перейменовується
 * у фінальну назву. Якщо провайдер не підтримує rename, публікація відхиляється
 * і staging-файл видаляється — неповний файл не видається за готовий.
 */
class DocumentPublisher<ID>(
    private val rename: (ID, String) -> ID?,
    private val delete: (ID) -> Unit,
) {
    private var publishedId: ID? = null
    private var discarded = false

    @Synchronized
    fun publish(stagingId: ID, finalName: String): ID? {
        if (discarded) return null
        publishedId?.let { return it }
        val renamed = rename(stagingId, finalName) ?: return null
        publishedId = renamed
        return renamed
    }

    @Synchronized
    fun discard(stagingId: ID) {
        if (discarded || publishedId != null) return
        discarded = true
        runCatching { delete(stagingId) }
    }
}

/** SAF staging-файл, який отримує фінальну назву лише після успішної перевірки. */
class DocumentPendingSave(
    private val context: Context,
    private val stagingUri: Uri,
    private val finalName: String,
    override val sizeBytes: Long,
    override val inspection: MediaInspection,
) : PendingSave {
    private val publisher = DocumentPublisher<Uri>(
        rename = { uri, name -> DocumentsContract.renameDocument(context.contentResolver, uri, name) },
        delete = { uri -> DocumentsContract.deleteDocument(context.contentResolver, uri) },
    )

    @Volatile private var publishedUri: Uri? = null

    override val uri: Uri
        get() = publishedUri ?: stagingUri

    @Synchronized
    override fun publish(): Boolean {
        publishedUri?.let { return true }
        val renamed = publisher.publish(stagingUri, finalName) ?: return false
        publishedUri = renamed
        return true
    }

    @Synchronized
    override fun discard() {
        if (publishedUri != null) return
        publisher.discard(stagingUri)
    }
}

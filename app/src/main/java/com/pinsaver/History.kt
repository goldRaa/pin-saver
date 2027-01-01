package com.pinsaver

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File

/** Запис історії завантажень. */
data class HistoryEntry(
    val pinId: String,
    val title: String,
    val fileName: String,
    val uri: String,
    val timeMillis: Long,
    val mode: SaveMode,
    val sizeBytes: Long,
    val durationMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val sourceUrl: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("pinId", pinId)
        put("title", title)
        put("fileName", fileName)
        put("uri", uri)
        put("time", timeMillis)
        // Enum зберігається назвою (стабільно до зміни порядку значень).
        put("mode", mode.name)
        put("size", sizeBytes)
        if (durationMs > 0) put("durationMs", durationMs)
        if (width > 0) put("width", width)
        if (height > 0) put("height", height)
        if (!sourceUrl.isNullOrBlank()) put("sourceUrl", sourceUrl)
    }

    companion object {
        fun fromJson(o: JSONObject): HistoryEntry {
            val pinId = o.optString("pinId")
            val uri = o.optString("uri")
            // Запис без ідентифікатора або URI не має сенсу — відкидаємо лише його.
            if (pinId.isBlank() || uri.isBlank()) throw JSONException("history record without pinId/uri")
            return HistoryEntry(
                pinId = pinId,
                title = o.optString("title"),
                fileName = o.optString("fileName"),
                uri = uri,
                timeMillis = o.optLong("time"),
                mode = parseMode(o),
                sizeBytes = o.optLong("size"),
                durationMs = o.optLong("durationMs", 0L),
                width = o.optInt("width", 0),
                height = o.optInt("height", 0),
                sourceUrl = o.optString("sourceUrl").takeIf { it.isNotBlank() },
            )
        }

        private fun parseMode(o: JSONObject): SaveMode {
            return when (val raw = o.opt("mode")) {
                is String -> SaveMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                    ?: SaveMode.VIDEO_WITH_AUDIO
                // Старий формат: mode зберігався ordinal-числом.
                is Number -> SaveMode.entries.getOrElse(raw.toInt()) { SaveMode.VIDEO_WITH_AUDIO }
                else -> SaveMode.VIDEO_WITH_AUDIO
            }
        }
    }
}

/**
 * Історія завантажень у SharedPreferences.
 *
 * Схема v2: `{"version":2,"entries":[…]}`, mode — рядком. Старий формат
 * (голий JSON-масив) читається як fallback і мігрує при наступному записі.
 * Кожен запис парситься ізольовано: один пошкоджений елемент не знищує всю історію.
 */
class HistoryStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Усі записи, від свіжіших до старіших. */
    fun all(): List<HistoryEntry> = synchronized(lock) {
        val entries = readVersioned() ?: readLegacy() ?: return emptyList()
        return entries.sortedByDescending { it.timeMillis }
    }

    /** Запис для піна, якщо він уже завантажувався. */
    fun find(pinId: String): HistoryEntry? = all().firstOrNull { it.pinId == pinId }

    /**
     * Запис для піна, лише якщо файл справді доступний.
     * Якщо файл видалено (галерея/користувач) або доступ втрачено — застарілий
     * запис прибирається, щоб не блокувати повторне завантаження.
     */
    fun findDownloaded(pinId: String, isAvailable: (String) -> Boolean): HistoryEntry? {
        val entry = find(pinId) ?: return null
        val available = runCatching { isAvailable(entry.uri) }.getOrDefault(false)
        if (available) return entry
        remove(pinId)
        return null
    }

    /** Додає або оновлює запис. */
    fun add(entry: HistoryEntry) = synchronized(lock) {
        val others = all().filterNot { it.pinId == entry.pinId }
        save(listOf(entry) + others)
    }

    fun remove(pinId: String) = synchronized(lock) {
        save(all().filterNot { it.pinId == pinId })
    }

    fun clear() = synchronized(lock) {
        prefs.edit().remove(KEY_ENTRIES_V2).remove(KEY_ENTRIES_LEGACY).apply()
    }

    private fun readVersioned(): List<HistoryEntry>? {
        val raw = prefs.getString(KEY_ENTRIES_V2, null) ?: return null
        return runCatching {
            val root = JSONObject(raw)
            parseEntries(root.optJSONArray("entries") ?: JSONArray())
        }.getOrNull()
    }

    private fun readLegacy(): List<HistoryEntry>? {
        val raw = prefs.getString(KEY_ENTRIES_LEGACY, null) ?: return null
        return runCatching { parseEntries(JSONArray(raw)) }.getOrNull()
    }

    private fun parseEntries(arr: JSONArray): List<HistoryEntry> {
        val result = ArrayList<HistoryEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val entry = runCatching { HistoryEntry.fromJson(item) }.getOrNull() ?: continue
            result.add(entry)
        }
        return result
    }

    private fun save(entries: List<HistoryEntry>) {
        val arr = JSONArray()
        entries.take(MAX_ENTRIES).forEach { arr.put(it.toJson()) }
        val root = JSONObject()
            .put("version", SCHEMA_VERSION)
            .put("entries", arr)
        prefs.edit()
            .putString(KEY_ENTRIES_V2, root.toString())
            .remove(KEY_ENTRIES_LEGACY)
            .apply()
    }

    private companion object {
        /**
         * Серіалізує read-modify-write історії: сервіс пише з IO-потоку, UI може
         * видаляти/чистити одночасно; без спільного lock останній writer губив би зміни.
         */
        val lock = Any()
        const val PREFS = "pinsaver_history"
        const val KEY_ENTRIES_V2 = "entries_v2"
        const val KEY_ENTRIES_LEGACY = "entries"
        const val SCHEMA_VERSION = 2
        const val MAX_ENTRIES = 100
    }
}

/** Робота з фактичним файлом, на який вказує запис історії. */
object SavedFiles {

    /** Чи існує файл і чи можна його відкрити (з захистом від SecurityException). */
    fun isAvailable(context: Context, uriString: String): Boolean {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        return when (uri.scheme?.lowercase()) {
            "file" -> {
                val path = uri.path ?: return false
                val file = File(path)
                file.exists() && file.length() > 0
            }
            "content" -> runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { fd ->
                    fd.length != 0L
                } ?: false
            }.getOrDefault(false)
            else -> false
        }
    }

    /** Фактичний розмір файла за даними провайдера (або null, якщо невідомий). */
    fun querySize(context: Context, uri: Uri): Long? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
    }.getOrNull()?.takeIf { it >= 0 }

    /** Видаляє фізичний файл (MediaStore/SAF/файл). Повертає true, якщо видалено. */
    fun delete(context: Context, uriString: String): Boolean {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        return when (uri.scheme?.lowercase()) {
            "file" -> runCatching { File(uri.path ?: return false).delete() }.getOrDefault(false)
            "content" -> runCatching {
                if (DocumentsContract.isDocumentUri(context, uri)) {
                    DocumentsContract.deleteDocument(context.contentResolver, uri)
                } else {
                    context.contentResolver.delete(uri, null, null) > 0
                }
            }.getOrDefault(false)
            else -> false
        }
    }
}

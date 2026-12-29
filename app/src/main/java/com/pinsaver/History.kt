package com.pinsaver

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Запис історії завантажень. */
data class HistoryEntry(
    val pinId: String,
    val title: String,
    val fileName: String,
    val uri: String,
    val timeMillis: Long,
    val mode: SaveMode,
    val sizeBytes: Long,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("pinId", pinId)
        put("title", title)
        put("fileName", fileName)
        put("uri", uri)
        put("time", timeMillis)
        put("mode", mode.ordinal)
        put("size", sizeBytes)
    }

    companion object {
        fun fromJson(o: JSONObject): HistoryEntry = HistoryEntry(
            pinId = o.getString("pinId"),
            title = o.optString("title"),
            fileName = o.optString("fileName"),
            uri = o.getString("uri"),
            timeMillis = o.optLong("time"),
            mode = SaveMode.entries.getOrElse(o.optInt("mode")) { SaveMode.VIDEO_WITH_AUDIO },
            sizeBytes = o.optLong("size"),
        )
    }
}

/**
 * Історія завантажень у SharedPreferences (JSON-масив).
 * Максимум [MAX_ENTRIES] записів; повторне завантаження того ж піна
 * оновлює існуючий запис замість дублювання.
 */
class HistoryStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Усі записи, від свіжіших до старіших. */
    fun all(): List<HistoryEntry> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        val parsed = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { HistoryEntry.fromJson(arr.getJSONObject(it)) }
        }.getOrNull()
        return (parsed ?: return emptyList()).sortedByDescending { it.timeMillis }
    }

    /** Запис для піна, якщо він уже завантажувався. */
    fun find(pinId: String): HistoryEntry? = all().firstOrNull { it.pinId == pinId }

    /** Додає або оновлює запис. */
    fun add(entry: HistoryEntry) {
        val others = all().filterNot { it.pinId == entry.pinId }
        save(listOf(entry) + others)
    }

    fun remove(pinId: String) {
        save(all().filterNot { it.pinId == pinId })
    }

    fun clear() {
        prefs.edit().remove(KEY_ENTRIES).apply()
    }

    private fun save(entries: List<HistoryEntry>) {
        val arr = JSONArray()
        entries.take(MAX_ENTRIES).forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_ENTRIES, arr.toString()).apply()
    }

    private companion object {
        const val PREFS = "pinsaver_history"
        const val KEY_ENTRIES = "entries"
        const val MAX_ENTRIES = 100
    }
}

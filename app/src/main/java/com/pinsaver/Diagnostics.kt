package com.pinsaver

import android.content.Context
import org.json.JSONObject

/**
 * Локальна діагностика останньої помилки (стадія pipeline, тип помилки, формат).
 * Ніколи не зберігає URL із параметрами, токени чи cookies: усі URL замінюються
 * на `[url]`, текст обмежується і очищується від переносів рядків.
 */
object Diagnostics {
    private const val PREFS = "pinsaver_diagnostics"
    private const val KEY_LAST = "last_error"
    private const val MAX_MESSAGE = 400
    private val urlRegex = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    private val controlRegex = Regex("""[\r\n\t]+""")

    fun sanitize(message: String?): String =
        (message ?: "")
            .replace(urlRegex, "[url]")
            .replace(controlRegex, " ")
            .trim()
            .take(MAX_MESSAGE)

    fun record(context: Context, stage: String, error: Throwable, format: String? = null) {
        val record = JSONObject().apply {
            put("time", System.currentTimeMillis())
            put("stage", sanitize(stage))
            put("error", error.javaClass.simpleName + ": " + sanitize(error.message))
            if (!format.isNullOrBlank()) put("format", sanitize(format))
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST, record.toString()).apply()
    }

    /** Людиночитний опис останньої помилки для екрана налаштувань (або null). */
    fun last(context: Context): String? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            buildString {
                o.optString("stage").takeIf { it.isNotBlank() }?.let { append("[").append(it).append("] ") }
                append(o.optString("error"))
                o.optString("format").takeIf { it.isNotBlank() }?.let { append(" (").append(it).append(")") }
            }
        }.getOrNull()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_LAST).apply()
    }
}

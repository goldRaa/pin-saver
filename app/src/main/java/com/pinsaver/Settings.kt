package com.pinsaver

import android.content.Context

/** Що зберігати з піна. */
enum class SaveMode { VIDEO_WITH_AUDIO, VIDEO_ONLY, AUDIO_ONLY }

/** Якість: максимальна коротша сторона кадру; 0 = найкраща доступна. */
enum class Quality(val capDimension: Int) { BEST(0), P720(720), P480(480), P240(240) }

data class AppSettings(
    val folderUri: String?,
    val folderName: String?,
    val quality: Quality,
    val mode: SaveMode,
    val wifiOnly: Boolean,
    val confirm: Boolean,
)

/**
 * Налаштування в SharedPreferences (маленький застосунок, DataStore надлишковий).
 * Порядок значень [Quality]/[SaveMode] має збігатися з R.array.quality_labels/mode_labels.
 */
object SettingsStore {
    private const val PREFS = "pinsaver_settings"
    private const val KEY_FOLDER_URI = "folder_uri"
    private const val KEY_FOLDER_NAME = "folder_name"
    private const val KEY_QUALITY = "quality"
    private const val KEY_MODE = "mode"
    private const val KEY_WIFI_ONLY = "wifi_only"
    private const val KEY_CONFIRM = "confirm"

    fun get(context: Context): AppSettings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return AppSettings(
            folderUri = p.getString(KEY_FOLDER_URI, null),
            folderName = p.getString(KEY_FOLDER_NAME, null),
            quality = p.getInt(KEY_QUALITY, Quality.BEST.ordinal).toEnum(),
            mode = p.getInt(KEY_MODE, SaveMode.VIDEO_WITH_AUDIO.ordinal).toEnum(),
            wifiOnly = p.getBoolean(KEY_WIFI_ONLY, false),
            confirm = p.getBoolean(KEY_CONFIRM, false),
        )
    }

    fun setFolder(context: Context, uri: String?, name: String?) {
        prefs(context).edit()
            .putString(KEY_FOLDER_URI, uri)
            .putString(KEY_FOLDER_NAME, name)
            .apply()
    }

    fun setQuality(context: Context, quality: Quality) {
        prefs(context).edit().putInt(KEY_QUALITY, quality.ordinal).apply()
    }

    fun setMode(context: Context, mode: SaveMode) {
        prefs(context).edit().putInt(KEY_MODE, mode.ordinal).apply()
    }

    fun setWifiOnly(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_WIFI_ONLY, value).apply()
    }

    fun setConfirm(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_CONFIRM, value).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private inline fun <reified T : Enum<T>> Int.toEnum(): T {
        val values = enumValues<T>()
        return values.getOrElse(this) { values.first() }
    }
}

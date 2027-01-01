package com.pinsaver

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences

/** Що зберігати з піна. */
enum class SaveMode { VIDEO_WITH_AUDIO, VIDEO_ONLY, AUDIO_ONLY }

/** Якість: максимальна коротша сторона кадру; 0 = найкраща доступна. */
enum class Quality(val capDimension: Int) { BEST(0), P720(720), P480(480), P240(240) }

/** Постійні налаштування користувача. */
data class AppSettings(
    val folderUri: String?,
    val folderName: String?,
    val quality: Quality,
    val mode: SaveMode,
    val wifiOnly: Boolean,
    val confirm: Boolean,
)

/**
 * Незмінна конфігурація ОДНОГО завдання завантаження.
 *
 * Створюється на момент старту завдання (з постійних налаштувань або вибору
 * в діалозі підтвердження) і передається в сервіс через Intent. Сервіс не
 * перечитує глобальні налаштування посеред роботи: тимчасовий вибір якості
 * чи режиму не змінює постійних налаштувань і не впливає на інші завдання.
 */
data class DownloadConfig(
    val quality: Quality,
    val mode: SaveMode,
    val wifiOnly: Boolean,
    val folderUri: String?,
    val folderName: String?,
    /**
     * true — користувач явно підтвердив повторне завантаження (з історії/діалогу):
     * перевірка «вже є в історії» не блокує задачу. Дедуплікація серед активних
     * завдань працює завжди, незалежно від цього прапорця.
     */
    val force: Boolean = false,
) {
    fun writeTo(intent: Intent) {
        intent.putExtra(EXTRA_QUALITY, quality.name)
        intent.putExtra(EXTRA_MODE, mode.name)
        intent.putExtra(EXTRA_WIFI_ONLY, wifiOnly)
        intent.putExtra(EXTRA_FOLDER_URI, folderUri)
        intent.putExtra(EXTRA_FOLDER_NAME, folderName)
        intent.putExtra(EXTRA_FORCE, force)
    }

    companion object {
        const val EXTRA_QUALITY = "job_quality"
        const val EXTRA_MODE = "job_mode"
        const val EXTRA_WIFI_ONLY = "job_wifi_only"
        const val EXTRA_FOLDER_URI = "job_folder_uri"
        const val EXTRA_FOLDER_NAME = "job_folder_name"
        const val EXTRA_FORCE = "job_force"

        /** Знімок поточних налаштувань із можливим разовим перекриттям якості/режиму. */
        fun from(
            settings: AppSettings,
            quality: Quality = settings.quality,
            mode: SaveMode = settings.mode,
            force: Boolean = false,
        ): DownloadConfig = DownloadConfig(
            quality = quality,
            mode = mode,
            wifiOnly = settings.wifiOnly,
            folderUri = settings.folderUri,
            folderName = settings.folderName,
            force = force,
        )

        fun readFrom(intent: Intent): DownloadConfig = DownloadConfig(
            quality = Quality.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_QUALITY) }
                ?: Quality.BEST,
            mode = SaveMode.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_MODE) }
                ?: SaveMode.VIDEO_WITH_AUDIO,
            wifiOnly = intent.getBooleanExtra(EXTRA_WIFI_ONLY, false),
            folderUri = intent.getStringExtra(EXTRA_FOLDER_URI),
            folderName = intent.getStringExtra(EXTRA_FOLDER_NAME),
            force = intent.getBooleanExtra(EXTRA_FORCE, false),
        )
    }
}

/**
 * Налаштування в SharedPreferences (маленький застосунок, DataStore надлишковий).
 * Enum-и зберігаються рядками (стабільно до перестановки значень); старі
 * int-ordinal значення читаються як fallback і мігрують при наступному записі.
 */
object SettingsStore {
    private const val PREFS = "pinsaver_settings"
    private const val KEY_FOLDER_URI = "folder_uri"
    private const val KEY_FOLDER_NAME = "folder_name"
    private const val KEY_QUALITY_LEGACY = "quality"
    private const val KEY_MODE_LEGACY = "mode"
    private const val KEY_QUALITY = "quality_name"
    private const val KEY_MODE = "mode_name"
    private const val KEY_WIFI_ONLY = "wifi_only"
    private const val KEY_CONFIRM = "confirm"

    fun get(context: Context): AppSettings {
        val p = prefs(context)
        return AppSettings(
            folderUri = p.getString(KEY_FOLDER_URI, null),
            folderName = p.getString(KEY_FOLDER_NAME, null),
            quality = readEnum(p, KEY_QUALITY, KEY_QUALITY_LEGACY, Quality.BEST),
            mode = readEnum(p, KEY_MODE, KEY_MODE_LEGACY, SaveMode.VIDEO_WITH_AUDIO),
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
        prefs(context).edit().putString(KEY_QUALITY, quality.name).remove(KEY_QUALITY_LEGACY).apply()
    }

    fun setMode(context: Context, mode: SaveMode) {
        prefs(context).edit().putString(KEY_MODE, mode.name).remove(KEY_MODE_LEGACY).apply()
    }

    fun setWifiOnly(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_WIFI_ONLY, value).apply()
    }

    fun setConfirm(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_CONFIRM, value).apply()
    }

    /** Скидає всі налаштування до значень за замовчуванням (файли й історія не чіпаються). */
    fun resetToDefaults(context: Context) {
        prefs(context).edit()
            .remove(KEY_FOLDER_URI)
            .remove(KEY_FOLDER_NAME)
            .remove(KEY_QUALITY_LEGACY)
            .remove(KEY_MODE_LEGACY)
            .putString(KEY_QUALITY, Quality.BEST.name)
            .putString(KEY_MODE, SaveMode.VIDEO_WITH_AUDIO.name)
            .putBoolean(KEY_WIFI_ONLY, false)
            .putBoolean(KEY_CONFIRM, false)
            .apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private inline fun <reified T : Enum<T>> readEnum(
        p: SharedPreferences,
        nameKey: String,
        legacyKey: String,
        default: T,
    ): T {
        p.getString(nameKey, null)?.let { name ->
            enumValues<T>().firstOrNull { it.name == name }?.let { return it }
        }
        val legacy = runCatching { p.getInt(legacyKey, -1) }.getOrDefault(-1)
        return enumValues<T>().getOrElse(legacy) { default }
    }
}

package com.pinsaver

import android.content.Context
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DownloadConfigTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("pinsaver_settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `one-off quality and mode do not mutate persistent settings`() {
        SettingsStore.setQuality(context, Quality.BEST)
        SettingsStore.setMode(context, SaveMode.VIDEO_WITH_AUDIO)
        val before = SettingsStore.get(context)

        val config = DownloadConfig.from(before, Quality.P240, SaveMode.AUDIO_ONLY)
        assertEquals(Quality.P240, config.quality)
        assertEquals(SaveMode.AUDIO_ONLY, config.mode)

        val after = SettingsStore.get(context)
        assertEquals(Quality.BEST, after.quality)
        assertEquals(SaveMode.VIDEO_WITH_AUDIO, after.mode)
        assertEquals(before, after)
    }

    @Test
    fun `two jobs keep independent immutable configurations`() {
        val settings = SettingsStore.get(context)
        val first = DownloadConfig.from(settings, Quality.P720, SaveMode.VIDEO_ONLY)
        val second = DownloadConfig.from(settings, Quality.P240, SaveMode.AUDIO_ONLY)

        // Зміна глобальних налаштувань після створення не впливає на вже створені конфіги.
        SettingsStore.setQuality(context, Quality.BEST)
        SettingsStore.setMode(context, SaveMode.VIDEO_WITH_AUDIO)
        SettingsStore.setWifiOnly(context, true)

        assertEquals(Quality.P720, first.quality)
        assertEquals(SaveMode.VIDEO_ONLY, first.mode)
        assertEquals(Quality.P240, second.quality)
        assertEquals(SaveMode.AUDIO_ONLY, second.mode)
        assertNotEquals(first, second)
    }

    @Test
    fun `config survives intent round-trip`() {
        SettingsStore.setFolder(context, "content://tree/abc", "Movies")
        val original = DownloadConfig.from(SettingsStore.get(context), Quality.P480, SaveMode.VIDEO_ONLY)
        val intent = Intent()
        original.writeTo(intent)
        assertEquals(original, DownloadConfig.readFrom(intent))
    }

    @Test
    fun `missing extras fall back to safe defaults`() {
        val config = DownloadConfig.readFrom(Intent())
        assertEquals(Quality.BEST, config.quality)
        assertEquals(SaveMode.VIDEO_WITH_AUDIO, config.mode)
        assertEquals(false, config.wifiOnly)
        assertNull(config.folderUri)
    }

    @Test
    fun `legacy ordinal settings are still readable`() {
        context.getSharedPreferences("pinsaver_settings", Context.MODE_PRIVATE).edit()
            .putInt("quality", Quality.P480.ordinal)
            .putInt("mode", SaveMode.AUDIO_ONLY.ordinal)
            .commit()
        val settings = SettingsStore.get(context)
        assertEquals(Quality.P480, settings.quality)
        assertEquals(SaveMode.AUDIO_ONLY, settings.mode)
    }

    @Test
    fun `enum values are stored by name and reset restores defaults`() {
        SettingsStore.setQuality(context, Quality.P240)
        SettingsStore.setMode(context, SaveMode.VIDEO_ONLY)
        SettingsStore.setWifiOnly(context, true)
        SettingsStore.setConfirm(context, true)
        SettingsStore.setFolder(context, "content://tree/x", "X")

        val prefs = context.getSharedPreferences("pinsaver_settings", Context.MODE_PRIVATE)
        assertEquals(Quality.P240.name, prefs.getString("quality_name", null))
        assertEquals(SaveMode.VIDEO_ONLY.name, prefs.getString("mode_name", null))

        SettingsStore.resetToDefaults(context)
        val defaults = SettingsStore.get(context)
        assertEquals(AppSettings(null, null, Quality.BEST, SaveMode.VIDEO_WITH_AUDIO, false, false), defaults)
    }
}

package com.pinsaver

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.util.TypedValue
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import java.util.Locale

/**
 * Екран налаштувань (лаунчер-іконка). Без Compose — звичайні view,
 * щоб APK лишався крихітним. Розміри в dp/sp, кольори з теми (є світла
 * й темна теми), зміни одразу пишуться в SettingsStore.
 */
class SettingsActivity : ComponentActivity() {

    private lateinit var folderLabel: TextView
    private lateinit var regrantButton: Button
    private lateinit var qualityGroup: RadioGroup
    private lateinit var modeGroup: RadioGroup
    private lateinit var wifiCheck: CheckBox
    private lateinit var confirmCheck: CheckBox
    private lateinit var storageLabel: TextView
    private lateinit var diagnosticsLabel: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settings = SettingsStore.get(this)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp(), 16.dp(), 16.dp(), 24.dp())
        }

        content.addView(TextView(this).apply {
            text = getString(R.string.settings_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(themeColor(android.R.attr.textColorPrimary, android.R.color.black))
            setPadding(0, 0, 0, 8.dp())
        })

        // --- Збереження ---
        content.addView(sectionTitle(R.string.settings_folder))
        folderLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(themeColor(android.R.attr.textColorPrimary, android.R.color.black))
        }
        content.addView(folderLabel)
        content.addView(Button(this).apply {
            text = getString(R.string.settings_folder_choose)
            setOnClickListener { pickFolder() }
        })
        regrantButton = Button(this).apply {
            text = getString(R.string.settings_folder_regrant)
            setOnClickListener { pickFolder() }
            visibility = android.view.View.GONE
        }
        content.addView(regrantButton)
        content.addView(Button(this).apply {
            text = getString(R.string.settings_folder_reset)
            setOnClickListener {
                SettingsStore.setFolder(this@SettingsActivity, null, null)
                refreshFolderLabel()
            }
        })
        content.addView(divider())

        // --- Якість ---
        content.addView(sectionTitle(R.string.settings_quality))
        qualityGroup = RadioGroup(this)
        Quality.entries.forEachIndexed { i, quality ->
            qualityGroup.addView(RadioButton(this).apply {
                id = QUALITY_ID_BASE + i
                text = getString(qualityLabel(quality))
                isChecked = quality == settings.quality
            })
        }
        qualityGroup.setOnCheckedChangeListener { _, checkedId ->
            val index = checkedId - QUALITY_ID_BASE
            if (index in Quality.entries.indices) {
                SettingsStore.setQuality(this, Quality.entries[index])
            }
        }
        content.addView(qualityGroup)

        // --- Що зберігати ---
        content.addView(sectionTitle(R.string.settings_mode))
        modeGroup = RadioGroup(this)
        SaveMode.entries.forEachIndexed { i, mode ->
            modeGroup.addView(RadioButton(this).apply {
                id = MODE_ID_BASE + i
                text = getString(modeLabel(mode))
                isChecked = mode == settings.mode
            })
        }
        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            val index = checkedId - MODE_ID_BASE
            if (index in SaveMode.entries.indices) {
                SettingsStore.setMode(this, SaveMode.entries[index])
            }
        }
        content.addView(modeGroup)
        content.addView(divider())

        // --- Перемикачі ---
        wifiCheck = CheckBox(this).apply {
            text = getString(R.string.settings_wifi_only)
            isChecked = settings.wifiOnly
            setOnCheckedChangeListener { _, v -> SettingsStore.setWifiOnly(this@SettingsActivity, v) }
        }
        confirmCheck = CheckBox(this).apply {
            text = getString(R.string.settings_confirm)
            isChecked = settings.confirm
            setOnCheckedChangeListener { _, v -> SettingsStore.setConfirm(this@SettingsActivity, v) }
        }
        content.addView(wifiCheck)
        content.addView(confirmCheck)
        content.addView(divider())

        // --- Історія та пам'ять ---
        content.addView(sectionTitle(R.string.settings_history))
        storageLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(themeColor(android.R.attr.textColorSecondary, android.R.color.darker_gray))
        }
        content.addView(storageLabel)
        content.addView(Button(this).apply {
            text = getString(R.string.settings_history)
            setOnClickListener {
                startActivity(Intent(this@SettingsActivity, HistoryActivity::class.java))
            }
        })
        content.addView(Button(this).apply {
            text = getString(R.string.settings_clear_cache)
            setOnClickListener { clearStaleCache() }
        })
        diagnosticsLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(themeColor(android.R.attr.textColorSecondary, android.R.color.darker_gray))
            setPadding(0, 8.dp(), 0, 0)
            visibility = android.view.View.GONE
        }
        content.addView(diagnosticsLabel)
        content.addView(divider())

        // --- Скидання ---
        content.addView(Button(this).apply {
            text = getString(R.string.settings_reset_defaults)
            setOnClickListener { confirmReset() }
        })

        setContentView(ScrollView(this).apply { addView(content) })

        refreshFolderLabel()
        refreshStorageInfo()
    }

    override fun onResume() {
        super.onResume()
        refreshFolderLabel()
        refreshStorageInfo()
    }

    private fun refreshFolderLabel() {
        val settings = SettingsStore.get(this)
        val name = settings.folderName
        val uri = settings.folderUri
        if (name == null || uri == null) {
            folderLabel.text = getString(R.string.settings_folder_default)
            regrantButton.visibility = android.view.View.GONE
            return
        }
        val accessible = hasPersistedFolderAccess(uri)
        folderLabel.text = if (accessible) {
            name
        } else {
            "$name — ${getString(R.string.settings_folder_missing_permission)}"
        }
        regrantButton.visibility = if (accessible) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun refreshStorageInfo() {
        val entries = HistoryStore(this).all()
        val totalBytes = entries.sumOf { it.sizeBytes }
        val tempBytes = TempFiles.totalSizeBytes(cacheDir)
        storageLabel.text = getString(
            R.string.settings_storage_entries,
            entries.size,
            formatMb(totalBytes),
        ) + "\n" + getString(R.string.settings_storage_temp, formatMb(tempBytes))
        val lastError = Diagnostics.last(this)
        diagnosticsLabel.visibility = if (lastError == null) android.view.View.GONE else android.view.View.VISIBLE
        diagnosticsLabel.text = lastError?.let { "${getString(R.string.settings_diagnostics)}: $it" }
    }

    private fun hasPersistedFolderAccess(uriString: String): Boolean = runCatching {
        val uri = Uri.parse(uriString)
        contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
    }.getOrDefault(false)

    private fun clearStaleCache() {
        val removed = TempFiles.cleanupStale(cacheDir)
        toast(if (removed > 0) getString(R.string.settings_cache_cleared) else getString(R.string.settings_cache_empty))
        refreshStorageInfo()
    }

    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setMessage(R.string.settings_reset_defaults_confirm)
            .setPositiveButton(R.string.settings_reset_defaults) { _, _ ->
                SettingsStore.resetToDefaults(this)
                applySettingsToViews(SettingsStore.get(this))
                refreshFolderLabel()
                refreshStorageInfo()
                toast(getString(R.string.settings_reset_done))
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun applySettingsToViews(settings: AppSettings) {
        qualityGroup.check(QUALITY_ID_BASE + settings.quality.ordinal)
        modeGroup.check(MODE_ID_BASE + settings.mode.ordinal)
        wifiCheck.isChecked = settings.wifiOnly
        confirmCheck.isChecked = settings.confirm
    }

    private fun pickFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )
        }
        pickFolderLauncher.launch(intent)
    }

    private val pickFolderLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val uri = result.data?.data ?: return@registerForActivityResult
        val grantedFlags = result.data?.flags ?: 0
        val persistableFlags = grantedFlags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        runCatching { contentResolver.takePersistableUriPermission(uri, persistableFlags) }
        val name = queryDisplayName(uri)
        SettingsStore.setFolder(this, uri.toString(), name ?: uri.lastPathSegment)
        refreshFolderLabel()
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        val documentUri = DocumentsContract.buildDocumentUriUsingTree(
            uri,
            DocumentsContract.getTreeDocumentId(uri),
        )
        contentResolver.query(
            documentUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    private fun sectionTitle(titleRes: Int): TextView = TextView(this).apply {
        text = getString(titleRes)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(themeColor(android.R.attr.textColorPrimary, android.R.color.black))
        setPadding(0, 16.dp(), 0, 4.dp())
    }

    private fun divider(): android.view.View = android.view.View(this).apply {
        setBackgroundColor(themeColor(android.R.attr.colorControlNormal, android.R.color.darker_gray))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (1 * resources.displayMetrics.density).toInt(),
        ).apply { topMargin = 8.dp() }
        alpha = 0.25f
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()

    private fun themeColor(attr: Int, fallback: Int): Int {
        val typed = obtainStyledAttributes(intArrayOf(attr))
        return try {
            val color = typed.getColor(0, 0)
            if (color != 0) color else androidx.core.content.ContextCompat.getColor(this, fallback)
        } finally {
            typed.recycle()
        }
    }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))

    private fun qualityLabel(quality: Quality): Int = when (quality) {
        Quality.BEST -> R.string.quality_best
        Quality.P720 -> R.string.quality_720
        Quality.P480 -> R.string.quality_480
        Quality.P240 -> R.string.quality_240
    }

    private fun modeLabel(mode: SaveMode): Int = when (mode) {
        SaveMode.VIDEO_WITH_AUDIO -> R.string.mode_video_audio
        SaveMode.VIDEO_ONLY -> R.string.mode_video
        SaveMode.AUDIO_ONLY -> R.string.mode_audio
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val QUALITY_ID_BASE = 1000
        const val MODE_ID_BASE = 2000
    }
}

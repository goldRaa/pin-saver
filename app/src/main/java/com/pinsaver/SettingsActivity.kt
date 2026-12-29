package com.pinsaver

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity

/**
 * Екран налаштувань (лаунчер-іконка). Без Compose — звичайні view,
 * щоб APK лишався крихітним. Усі зміни одразу пишуться в SettingsStore.
 */
class SettingsActivity : ComponentActivity() {

    private lateinit var folderLabel: TextView
    private lateinit var qualityGroup: RadioGroup
    private lateinit var modeGroup: RadioGroup
    private lateinit var wifiCheck: CheckBox
    private lateinit var confirmCheck: CheckBox

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settings = SettingsStore.get(this)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }

        content.addView(TextView(this).apply {
            text = getString(R.string.settings_title)
            textSize = 20f
            setPadding(0, 0, 0, 40)
        })

        // Тека збереження
        content.addView(sectionTitle(R.string.settings_folder))
        folderLabel = TextView(this).apply { textSize = 15f }
        content.addView(folderLabel)
        content.addView(Button(this).apply {
            text = getString(R.string.settings_folder_choose)
            setOnClickListener { pickFolder() }
        })
        content.addView(Button(this).apply {
            text = getString(R.string.settings_folder_reset)
            setOnClickListener {
                SettingsStore.setFolder(this@SettingsActivity, null, null)
                refreshFolderLabel()
            }
        })

        // Якість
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

        // Що зберігати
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

        // Перемикачі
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

        content.addView(Button(this).apply {
            text = getString(R.string.settings_history)
            setOnClickListener {
                startActivity(Intent(this@SettingsActivity, HistoryActivity::class.java))
            }
        })

        setContentView(ScrollView(this).apply { addView(content) })

        refreshFolderLabel()
    }

    private fun refreshFolderLabel() {
        val name = SettingsStore.get(this).folderName
        folderLabel.text = name ?: getString(R.string.settings_folder_default)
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
        SettingsStore.setFolder(this, uri.toString(), name)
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
        )
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    private fun sectionTitle(titleRes: Int): TextView = TextView(this).apply {
        text = if (titleRes == 0) "" else getString(titleRes)
        textSize = 16f
        setPadding(0, 48, 0, 12)
    }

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

    private companion object {
        const val QUALITY_ID_BASE = 1000
        const val MODE_ID_BASE = 2000
    }
}

package com.pinsaver

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.RadioGroup
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat

/**
 * Share-ціль: отримує текст від Pinterest/браузера, витягує посилання
 * і передає роботу [DownloadService]. Власного UI не має.
 */
class ShareReceiverActivity : ComponentActivity() {

    private var pendingUrl: String? = null
    private val storagePermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val url = pendingUrl
        pendingUrl = null
        if (granted && url != null) continueWithUrl(url) else {
            toast(getString(R.string.toast_failed, "storage permission denied"))
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT)
            ?: intent?.getStringExtra(Intent.EXTRA_SUBJECT)
        val url = PinLinkParser.findPinterestUrl(text)
        if (url == null) {
            toast(getString(R.string.toast_no_link))
            finish()
            return
        }
        val pinId = PinLinkParser.pinIdFrom(url)
        if (pinId == null && !PinLinkParser.isShortLink(url)) {
            toast(getString(R.string.toast_bad_link))
            finish()
            return
        }
        requestNotificationPermissionIfNeeded()
        val usesCustomFolder = SettingsStore.get(this).folderUri != null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !usesCustomFolder &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingUrl = url
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        continueWithUrl(url)
    }

    private fun continueWithUrl(url: String) {
        val pinId = PinLinkParser.pinIdFrom(url)
        // Дубль-детект: якщо цей пін уже завантажений — пропонуємо відкрити
        // наявний файл замість повторного завантаження.
        val existing = pinId?.let { HistoryStore(this).find(it) }
        if (existing != null) {
            showDuplicateDialog(url, existing)
            return
        }

        if (SettingsStore.get(this).confirm) {
            showConfirmDialog(url)
        } else {
            DownloadService.start(this, url)
            finish()
        }
    }

    /** «Вже завантажено» — відкрити наявний файл або завантажити знову. */
    private fun showDuplicateDialog(url: String, entry: HistoryEntry) {
        AlertDialog.Builder(this)
            .setTitle(R.string.dup_title)
            .setMessage(getString(R.string.dup_message, entry.title.ifBlank { entry.pinId }))
            .setNeutralButton(R.string.dialog_cancel) { _, _ -> finish() }
            .setNegativeButton(R.string.dup_download) { _, _ ->
                DownloadService.start(this, url)
                finish()
            }
            .setPositiveButton(R.string.dup_open) { _, _ ->
                startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(entry.uri))
                        .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION),
                )
                finish()
            }
            .show()
    }

    /** Діалог «Завантажити?» із вибором якості й змісту на цей раз. */
    private fun showConfirmDialog(url: String) {
        val settings = SettingsStore.get(this)
        val view = layoutInflater.inflate(R.layout.dialog_confirm, null)
        val qualityGroup = view.findViewById<RadioGroup>(R.id.quality_group)
        val modeGroup = view.findViewById<RadioGroup>(R.id.mode_group)

        val qualityLabels = intArrayOf(
            R.string.quality_best, R.string.quality_720, R.string.quality_480, R.string.quality_240,
        )
        val modeLabels = intArrayOf(
            R.string.mode_video_audio, R.string.mode_video, R.string.mode_audio,
        )
        var selectedQuality = settings.quality
        var selectedMode = settings.mode

        // Слухачи на групах (не на кнопках) — інакше RadioGroup перестане знімати
        // вибір з сусідніх варіантів.
        fun checkedIndex(group: RadioGroup): Int =
            (0 until group.childCount).indexOfFirst { i ->
                (group.getChildAt(i) as? android.widget.CompoundButton)?.isChecked == true
            }

        Quality.entries.forEachIndexed { i, quality ->
            qualityGroup.addView(android.widget.RadioButton(this).apply {
                text = getString(qualityLabels[i])
                isChecked = quality == settings.quality
            })
        }
        SaveMode.entries.forEachIndexed { i, mode ->
            modeGroup.addView(android.widget.RadioButton(this).apply {
                text = getString(modeLabels[i])
                isChecked = mode == settings.mode
            })
        }
        qualityGroup.setOnCheckedChangeListener { group, _ ->
            val index = checkedIndex(group)
            if (index in Quality.entries.indices) selectedQuality = Quality.entries[index]
        }
        modeGroup.setOnCheckedChangeListener { group, _ ->
            val index = checkedIndex(group)
            if (index in SaveMode.entries.indices) selectedMode = SaveMode.entries[index]
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_confirm_title)
            .setView(view)
            .setNegativeButton(R.string.dialog_cancel) { _, _ -> finish() }
            .setPositiveButton(R.string.dialog_download) { _, _ ->
                SettingsStore.setQuality(this, selectedQuality)
                SettingsStore.setMode(this, selectedMode)
                DownloadService.start(this, url)
                finish()
            }
            .show()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val REQUEST_NOTIFICATIONS = 1
    }
}

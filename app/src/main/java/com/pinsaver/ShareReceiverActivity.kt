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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Share-ціль: отримує текст від Pinterest/браузера, витягує посилання
 * і передає роботу [DownloadService]. Власного UI не має (крім діалогів).
 */
class ShareReceiverActivity : ComponentActivity() {

    private var pendingUrls: List<String>? = null
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val storagePermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val urls = pendingUrls
        pendingUrls = null
        if (granted && urls != null) continueWithUrls(urls) else {
            toast(getString(R.string.toast_failed, "storage permission denied"))
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT)
            ?: intent?.getStringExtra(Intent.EXTRA_SUBJECT)
        val urls = normaliseUrls(PinLinkParser.findAllPinterestUrls(text))
        if (urls.isEmpty()) {
            toast(getString(R.string.toast_no_link))
            finish()
            return
        }
        requestNotificationPermissionIfNeeded()
        val usesCustomFolder = SettingsStore.get(this).folderUri != null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !usesCustomFolder &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingUrls = urls
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        continueWithUrls(urls)
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    /** Повні Pinterest URL нормалізуємо до канонічного вигляду (той самий пін — один URL). */
    private fun normaliseUrls(raw: List<String>): List<String> =
        raw.map { url -> PinLinkParser.pinIdFrom(url)?.let(PinLinkParser::canonicalPinUrl) ?: url }
            .distinct()

    private fun continueWithUrls(urls: List<String>) {
        if (urls.size > 1) {
            prepareBatch(urls)
            return
        }
        continueWithUrl(urls[0])
    }

    /**
     * Пакетний розбір через ту саму [DownloadPipeline], що й для одиночного
     * посилання: короткі `pin.it` розкриваються, дублікати за Pin ID
     * згортаються, некоректні елементи відкидаються незалежно від решти.
     */
    private fun prepareBatch(urls: List<String>) {
        uiScope.launch {
            val plan = withContext(Dispatchers.IO) { DownloadPipeline.planBatch(client, urls) }
            if (isFinishing || isDestroyed) return@launch
            if (plan.targets.isEmpty()) {
                toast(getString(R.string.toast_bad_link))
                finish()
                return@launch
            }
            if (plan.invalid.isNotEmpty()) toast(getString(R.string.toast_bad_link))
            showBatchDialog(plan.targets.map { it.canonicalUrl })
        }
    }

    /** Пакетне збереження: кілька посилань в одному Share Intent стають у чергу. */
    private fun showBatchDialog(urls: List<String>) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.batch_title, urls.size))
            .setMessage(getString(R.string.batch_message, urls.size))
            .setNegativeButton(R.string.dialog_cancel) { _, _ -> finish() }
            .setPositiveButton(R.string.dialog_download) { _, _ ->
                // Кожне завдання проходить повну перевірку в сервісі (у т.ч.
                // «вже є в історії» та in-flight дедуплікацію за Pin ID).
                val config = DownloadConfig.from(SettingsStore.get(this))
                urls.forEach { DownloadService.start(this, it, config) }
                finish()
            }
            .show()
    }

    private fun continueWithUrl(url: String) {
        uiScope.launch {
            val pin = withContext(Dispatchers.IO) {
                runCatching { DownloadPipeline.resolvePin(client, url) }.getOrNull()
            }
            if (isFinishing || isDestroyed) return@launch
            if (pin == null) {
                toast(getString(R.string.toast_bad_link))
                finish()
                return@launch
            }
            onResolvedPin(pin)
        }
    }

    private fun onResolvedPin(pin: ResolvedPin) {
        if (isFinishing || isDestroyed) return
        // Дубль-детект лише за ЖИВИМ файлом: запис для видаленого файла
        // прибирається, щоб повторне завантаження не блокувалось.
        val existing = HistoryStore(this).findDownloaded(pin.pinId) { uri ->
            SavedFiles.isAvailable(this, uri)
        }
        if (existing != null) {
            showDuplicateDialog(pin.canonicalUrl, existing)
            return
        }
        if (SettingsStore.get(this).confirm) {
            showConfirmDialog(pin.canonicalUrl)
        } else {
            startWithConfig(pin.canonicalUrl, DownloadConfig.from(SettingsStore.get(this)))
            finish()
        }
    }

    private fun startWithConfig(url: String, config: DownloadConfig) {
        DownloadService.start(this, url, config)
    }

    /** «Вже завантажено» — відкрити наявний файл або завантажити знову. */
    private fun showDuplicateDialog(url: String, entry: HistoryEntry) {
        AlertDialog.Builder(this)
            .setTitle(R.string.dup_title)
            .setMessage(getString(R.string.dup_message, entry.title.ifBlank { entry.pinId }))
            .setNeutralButton(R.string.dialog_cancel) { _, _ -> finish() }
            .setNegativeButton(R.string.dup_download) { _, _ ->
                // Явне «завантажити знову»: перевірка історії в сервісі не блокує.
                startWithConfig(url, DownloadConfig.from(SettingsStore.get(this), force = true))
                finish()
            }
            .setPositiveButton(R.string.dup_open) { _, _ ->
                runCatching {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, android.net.Uri.parse(entry.uri))
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    )
                }.onFailure { toast(getString(R.string.history_open_failed)) }
                finish()
            }
            .show()
    }

    /**
     * Діалог «Завантажити?» із вибором якості й змісту НА ЦЕЙ РАЗ.
     * Вибір передається як незмінний [DownloadConfig] у сервіс і НЕ змінює
     * постійних налаштувань користувача.
     */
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

        // Слухачі на групах (не на кнопках) — інакше RadioGroup перестане знімати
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
                val config = DownloadConfig.from(settings, selectedQuality, selectedMode)
                startWithConfig(url, config)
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

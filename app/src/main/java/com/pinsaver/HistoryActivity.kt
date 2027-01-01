package com.pinsaver

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import java.text.DateFormat
import java.util.Date

/**
 * Історія завантажень: thumbnail з локального файла, метадані, сортування,
 * стан доступності файла. «Очистити історію» видаляє лише записи;
 * «Видалити завантаження» — фізичний файл разом із записом.
 */
class HistoryActivity : ComponentActivity() {

    private enum class SortMode { NEWEST, OLDEST, SIZE, TITLE }

    private lateinit var listView: ListView
    private lateinit var emptyLabel: TextView
    private lateinit var store: HistoryStore
    private lateinit var thumbnails: ThumbnailLoader
    private var sortMode = SortMode.NEWEST

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = HistoryStore(this)
        thumbnails = ThumbnailLoader(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp(), 12.dp(), 16.dp(), 0)
        }

        // Верхній рядок: сортування + очистити історію (без видалення файлів).
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val sortSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@HistoryActivity,
                android.R.layout.simple_spinner_item,
                listOf(
                    getString(R.string.history_sort_newest),
                    getString(R.string.history_sort_oldest),
                    getString(R.string.history_sort_size),
                    getString(R.string.history_sort_title),
                ),
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            contentDescription = getString(R.string.history_sort_title)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val next = SortMode.entries.getOrElse(position) { SortMode.NEWEST }
                    if (next != sortMode) {
                        sortMode = next
                        refresh()
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        toolbar.addView(sortSpinner, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        toolbar.addView(Button(this).apply {
            text = getString(R.string.history_clear)
            setOnClickListener { confirmClear() }
        })
        root.addView(toolbar)

        emptyLabel = TextView(this).apply {
            text = getString(R.string.history_empty)
            visibility = View.GONE
            setPadding(0, 24.dp(), 0, 0)
        }
        root.addView(emptyLabel)
        listView = ListView(this)
        root.addView(
            listView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        thumbnails.clear()
        super.onDestroy()
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()

    private fun sorted(entries: List<HistoryEntry>): List<HistoryEntry> = when (sortMode) {
        SortMode.NEWEST -> entries.sortedByDescending { it.timeMillis }
        SortMode.OLDEST -> entries.sortedBy { it.timeMillis }
        SortMode.SIZE -> entries.sortedByDescending { it.sizeBytes }
        SortMode.TITLE -> entries.sortedBy { it.title.lowercase() }
    }

    private fun refresh() {
        val entries = sorted(store.all())
        emptyLabel.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        listView.adapter = HistoryAdapter(entries)
        listView.setOnItemClickListener { _, _, position, _ ->
            onEntryTap(entries[position])
        }
        listView.setOnItemLongClickListener { _, _, position, _ ->
            showActions(entries[position])
            true
        }
    }

    private fun onEntryTap(entry: HistoryEntry) {
        if (SavedFiles.isAvailable(this, entry.uri)) {
            openFile(entry)
        } else {
            AlertDialog.Builder(this)
                .setTitle(entry.title.ifBlank { entry.pinId })
                .setMessage(R.string.history_unavailable_message)
                .setPositiveButton(R.string.history_redownload) { _, _ -> redownload(entry) }
                .setNegativeButton(R.string.history_delete) { _, _ ->
                    store.remove(entry.pinId)
                    refresh()
                }
                .setNeutralButton(R.string.dialog_cancel, null)
                .show()
        }
    }

    private fun showActions(entry: HistoryEntry) {
        val available = SavedFiles.isAvailable(this, entry.uri)
        val actions = mutableListOf<String>()
        if (available) actions += getString(R.string.notif_action_open)
        actions += getString(R.string.history_redownload)
        actions += getString(R.string.history_copy_link)
        actions += getString(R.string.history_delete_download)
        actions += getString(R.string.history_delete)
        AlertDialog.Builder(this)
            .setTitle(entry.title.ifBlank { entry.pinId })
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    getString(R.string.notif_action_open) -> openFile(entry)
                    getString(R.string.history_redownload) -> redownload(entry)
                    getString(R.string.history_copy_link) -> copyLink(entry)
                    getString(R.string.history_delete_download) -> confirmDeleteDownload(entry)
                    getString(R.string.history_delete) -> confirmDeleteEntry(entry)
                }
            }
            .show()
    }

    private fun openFile(entry: HistoryEntry) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(entry.uri)).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }
            .onFailure { toast(getString(R.string.history_open_failed)) }
    }

    private fun redownload(entry: HistoryEntry) {
        val url = entry.sourceUrl ?: PinLinkParser.canonicalPinUrl(entry.pinId)
        // Явне повторне завантаження з історії: обхід перевірки «вже є в історії».
        DownloadService.start(this, url, DownloadConfig.from(SettingsStore.get(this), force = true))
        toast(getString(R.string.history_redownload_started))
    }

    private fun copyLink(entry: HistoryEntry) {
        val url = entry.sourceUrl ?: PinLinkParser.canonicalPinUrl(entry.pinId)
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("pin", url))
        toast(getString(R.string.history_link_copied))
    }

    /** Видаляє лише запис із історії; фізичний файл лишається. */
    private fun confirmDeleteEntry(entry: HistoryEntry) {
        AlertDialog.Builder(this)
            .setTitle(entry.title.ifBlank { entry.pinId })
            .setMessage(R.string.history_delete_confirm)
            .setPositiveButton(R.string.history_delete) { _, _ ->
                store.remove(entry.pinId)
                refresh()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    /** Видаляє фізичний файл (якщо є права) разом із записом історії. */
    private fun confirmDeleteDownload(entry: HistoryEntry) {
        AlertDialog.Builder(this)
            .setTitle(entry.title.ifBlank { entry.pinId })
            .setMessage(R.string.history_delete_download_confirm)
            .setPositiveButton(R.string.history_delete) { _, _ ->
                val deleted = SavedFiles.delete(this, entry.uri)
                if (deleted) {
                    store.remove(entry.pinId)
                    toast(getString(R.string.history_deleted))
                } else if (!SavedFiles.isAvailable(this, entry.uri)) {
                    // Файл уже був відсутній — просто прибираємо застарілий запис.
                    store.remove(entry.pinId)
                } else {
                    toast(getString(R.string.history_delete_file_failed))
                }
                refresh()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setMessage(R.string.history_clear_confirm)
            .setPositiveButton(R.string.history_clear) { _, _ ->
                store.clear()
                refresh()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun toast(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    private inner class HistoryAdapter(val entries: List<HistoryEntry>) : BaseAdapter() {
        private val dateFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        private val density = resources.displayMetrics.density

        override fun getCount(): Int = entries.size
        override fun getItem(position: Int): HistoryEntry = entries[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = (convertView as? LinearLayout) ?: buildRow()
            val entry = entries[position]
            val thumb = row.getChildAt(0) as ImageView
            val texts = row.getChildAt(1) as LinearLayout
            val titleView = texts.getChildAt(0) as TextView
            val metaView = texts.getChildAt(1) as TextView
            val detailsView = texts.getChildAt(2) as TextView

            titleView.text = entry.title.ifBlank { entry.pinId }
            val available = SavedFiles.isAvailable(this@HistoryActivity, entry.uri)
            titleView.setTextColor(if (available) primaryColor() else errorColor())

            val sizeMb = entry.sizeBytes / (1024.0 * 1024.0)
            metaView.text = buildString {
                append(dateFormat.format(Date(entry.timeMillis)))
                append(" • ")
                append("%.1f MB".format(sizeMb))
                if (!available) {
                    append(" • ")
                    append(getString(R.string.history_unavailable_badge))
                }
            }

            detailsView.text = buildList {
                entry.durationMs.takeIf { it > 0 }?.let { add(formatDuration(it)) }
                if (entry.width > 0 && entry.height > 0) add("${entry.width}×${entry.height}")
                add(modeLabel(entry.mode))
            }.joinToString(" • ")
            detailsView.visibility = if (detailsView.text.isNullOrBlank()) View.GONE else View.VISIBLE

            if (entry.mode == SaveMode.AUDIO_ONLY || !available) {
                thumb.tag = null
                thumb.setImageResource(R.drawable.ic_stat_download)
            } else {
                thumbnails.load(entry.uri, thumb)
            }
            row.contentDescription = titleView.text.toString() + ", " + metaView.text
            return row
        }

        private fun buildRow(): LinearLayout {
            val row = LinearLayout(this@HistoryActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 12.dp(), 0, 12.dp())
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val thumbSize = (56 * density).toInt()
            val thumb = ImageView(this@HistoryActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageResource(R.drawable.ic_stat_download)
            }
            row.addView(thumb, LinearLayout.LayoutParams(thumbSize, thumbSize).apply {
                marginEnd = 12.dp()
            })
            val texts = LinearLayout(this@HistoryActivity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(this@HistoryActivity).apply {
                textSize = 15f
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            texts.addView(TextView(this@HistoryActivity).apply {
                textSize = 13f
                setTextColor(secondaryColor())
            })
            texts.addView(TextView(this@HistoryActivity).apply {
                textSize = 12f
                setTextColor(secondaryColor())
            })
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            return row
        }

        private fun modeLabel(mode: SaveMode): String = when (mode) {
            SaveMode.VIDEO_WITH_AUDIO -> getString(R.string.mode_video_audio)
            SaveMode.VIDEO_ONLY -> getString(R.string.mode_video)
            SaveMode.AUDIO_ONLY -> getString(R.string.mode_audio)
        }

        private fun formatDuration(ms: Long): String {
            val totalSec = ms / 1000L
            val minutes = totalSec / 60
            val seconds = totalSec % 60
            return if (minutes >= 60) {
                "%d:%02d:%02d".format(minutes / 60, minutes % 60, seconds)
            } else {
                "%d:%02d".format(minutes, seconds)
            }
        }

        private fun primaryColor(): Int = themeColor(android.R.attr.textColorPrimary, android.R.color.black)

        private fun secondaryColor(): Int = themeColor(android.R.attr.textColorSecondary, android.R.color.darker_gray)

        private fun errorColor(): Int = ContextCompat.getColor(this@HistoryActivity, android.R.color.holo_red_dark)

        private fun themeColor(attr: Int, fallback: Int): Int {
            val typed = obtainStyledAttributes(intArrayOf(attr))
            return try {
                val color = typed.getColor(0, 0)
                if (color != 0) color else ContextCompat.getColor(this@HistoryActivity, fallback)
            } finally {
                typed.recycle()
            }
        }
    }
}

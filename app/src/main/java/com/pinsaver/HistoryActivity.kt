package com.pinsaver

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import java.text.DateFormat
import java.util.Date

/**
 * Історія завантажень: тап — відкрити файл, довгий тап — видалити запис,
 * кнопка вгорі — очистити всю історію.
 */
class HistoryActivity : ComponentActivity() {

    private lateinit var listView: ListView
    private lateinit var emptyLabel: TextView
    private lateinit var store: HistoryStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = HistoryStore(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }

        root.addView(Button(this).apply {
            text = getString(R.string.history_clear)
            setOnClickListener { confirmClear() }
        })
        emptyLabel = TextView(this).apply {
            text = getString(R.string.history_empty)
            visibility = View.GONE
            setPadding(0, 32, 0, 0)
        }
        root.addView(emptyLabel)
        listView = ListView(this)
        root.addView(
            listView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val entries = store.all()
        emptyLabel.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        listView.adapter = HistoryAdapter(entries)
        listView.setOnItemClickListener { _, _, position, _ ->
            openFile(entries[position])
        }
        listView.setOnItemLongClickListener { _, _, position, _ ->
            confirmDelete(entries[position])
            true
        }
    }

    private fun openFile(entry: HistoryEntry) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(entry.uri)).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }
    }

    private fun confirmDelete(entry: HistoryEntry) {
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

    private inner class HistoryAdapter(val entries: List<HistoryEntry>) : BaseAdapter() {
        private val dateFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)

        override fun getCount(): Int = entries.size
        override fun getItem(position: Int): HistoryEntry = entries[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@HistoryActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(16, 24, 16, 24)
            }
            if (row.childCount == 0) {
                row.addView(TextView(this@HistoryActivity).apply {
                    textSize = 15f
                    maxLines = 1
                })
                row.addView(TextView(this@HistoryActivity).apply {
                    textSize = 13f
                    setTextColor(ContextCompat.getColor(this@HistoryActivity, android.R.color.darker_gray))
                })
            }
            val entry = entries[position]
            (row.getChildAt(0) as TextView).text = entry.title.ifBlank { entry.pinId }
            val sizeMb = entry.sizeBytes / (1024.0 * 1024.0)
            val modeLabel = when (entry.mode) {
                SaveMode.VIDEO_WITH_AUDIO -> getString(R.string.mode_video_audio)
                SaveMode.VIDEO_ONLY -> getString(R.string.mode_video)
                SaveMode.AUDIO_ONLY -> getString(R.string.mode_audio)
            }
            (row.getChildAt(1) as TextView).text =
                "${dateFormat.format(Date(entry.timeMillis))} • %.1f MB • $modeLabel".format(sizeMb)
            return row
        }
    }
}

package com.pluteus.syncalarm

import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.pluteus.syncalarm.databinding.ActivityStorageBinding
import java.io.File

/**
 * ストレージ画面：この端末にダウンロード済みのファイル（曲・モデル・モーション）を
 * 一覧し、削除と（端末内ファイルの）再アップロードができる。開閉は端末ごと。
 * 行は「左端チェックボックス＋横幅いっぱいのファイル名（はみ出た部分は左右スワイプで確認）」、
 * 再アップロード／削除は右上ヘッダーのボタンがチェック中のファイルに作用する。
 */
class StorageActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStorageBinding

    private data class Item(
        val kind: String, // "bgm" | "vrm" | "vrma"
        val name: String,
        val size: Long,
        val local: Boolean,
        val file: File,
        val reuploadable: Boolean
    )

    private val items = mutableListOf<Item>()
    private val selected = mutableSetOf<String>() // キー = kind + "|" + name

    private fun keyOf(kind: String, name: String) = "$kind|$name"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogStore.init(this)
        CloudFiles.init(this)
        binding = ActivityStorageBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.storageCloseBtn.setOnClickListener { finish() }
        binding.storageReupBtn.setOnClickListener { reuploadSelected() }
        binding.storageDelBtn.setOnClickListener { deleteSelected() }
        render()
    }

    private fun fmtBytes(n: Long): String = when {
        n >= 1024 * 1024 -> "%.1f MB".format(n / 1024.0 / 1024.0)
        n >= 1024 -> "%.1f KB".format(n / 1024.0)
        else -> "$n B"
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun updateHeadBtns() {
        val sel = items.filter { selected.contains(keyOf(it.kind, it.name)) }
        binding.storageDelBtn.isEnabled = sel.isNotEmpty()
        binding.storageReupBtn.isEnabled = sel.any { it.reuploadable }
    }

    private fun reuploadSelected() {
        val sel = items.filter { selected.contains(keyOf(it.kind, it.name)) && it.reuploadable }
        if (sel.isEmpty()) {
            binding.storageStatus.text = "再アップロードできるファイル（端末内の曲）が選択されていません。"
            return
        }
        for (it in sel) {
            binding.storageStatus.text = "「" + it.name + "」をアップロード中…"
            CloudFiles.reupload(this, it.name)
        }
        binding.storageStatus.text = if (sel.size == 1) {
            "「" + sel[0].name + "」をアップロード中…"
        } else {
            sel.size.toString() + "件をアップロード中…"
        }
    }

    private fun deleteSelected() {
        val sel = items.filter { selected.contains(keyOf(it.kind, it.name)) }
        if (sel.isEmpty()) return
        AlertDialog.Builder(this)
            .setMessage("選択した" + sel.size + "件をこの端末から削除しますか？")
            .setPositiveButton("削除") { _, _ ->
                var bgmDeleted = false
                for (it in sel) {
                    try { it.file.delete() } catch (e: Exception) { }
                    if (it.kind == "bgm" && it.local) Prefs.removeLocalFile(this, it.name)
                    LogStore.add("読込", "「" + it.name + "」をストレージから削除しました")
                    if (it.kind == "bgm") bgmDeleted = true
                }
                if (bgmDeleted) { /* BGM一覧は次回開いたときに再読込される */ }
                binding.storageStatus.text = sel.size.toString() + "件削除しました。"
                render()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun sectionTitle(text: String) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@StorageActivity, R.color.text))
            setPadding(0, dp(14), 0, dp(6))
        }
        binding.storageContainer.addView(tv)
    }

    private fun emptyNote() {
        val tv = TextView(this).apply {
            text = "保存されているファイルはありません。"
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@StorageActivity, R.color.muted))
        }
        binding.storageContainer.addView(tv)
    }

    private fun fileRow(item: Item) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, dp(7))
        }
        val cb = CheckBox(this).apply {
            isChecked = selected.contains(keyOf(item.kind, item.name))
            setOnCheckedChangeListener { _, checked ->
                if (checked) selected.add(keyOf(item.kind, item.name))
                else selected.remove(keyOf(item.kind, item.name))
                updateHeadBtns()
            }
        }
        row.addView(cb)
        // ファイル名は横幅いっぱい、はみ出た部分は左右スワイプで確認できる
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nm = TextView(this).apply {
            text = item.name
            textSize = 13.5f
            isSingleLine = true
            setTextColor(ContextCompat.getColor(this@StorageActivity, R.color.text))
        }
        scroll.addView(nm)
        row.addView(scroll)
        val sz = TextView(this).apply {
            text = fmtBytes(item.size)
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@StorageActivity, R.color.muted))
            setPadding(dp(6), 0, 0, 0)
        }
        row.addView(sz)
        if (item.local) {
            val bd = TextView(this).apply {
                text = "端末内"
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@StorageActivity, R.color.muted))
                setPadding(dp(8), 0, 0, 0)
            }
            row.addView(bd)
        }
        binding.storageContainer.addView(row)
        val div = View(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@StorageActivity, R.color.line))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
        }
        binding.storageContainer.addView(div)
    }

    private fun render() {
        val c = binding.storageContainer
        c.removeAllViews()
        items.clear()
        selected.clear()

        // 曲（BGM）：files/bgm/
        sectionTitle("🎵 曲（BGM）")
        val bgmNames = Bgm.downloadedNames(this)
        val locals = Prefs.localFiles(this)
        if (bgmNames.isEmpty()) {
            emptyNote()
        } else {
            for (name in bgmNames.sorted()) {
                val f: File = Bgm.file(this, name)
                val isLocal = locals.contains(name)
                val it = Item("bgm", name, if (f.exists()) f.length() else 0, isLocal, f, isLocal)
                items.add(it)
                fileRow(it)
            }
        }

        // モデル（VRM）・モーション（VRMA）：files/holo-cache/
        sectionTitle("🧍 モデル（VRM）")
        renderHoloKind("vrm")
        sectionTitle("💃 モーション（VRMA）")
        renderHoloKind("vrma")

        updateHeadBtns()
    }

    private fun renderHoloKind(kind: String) {
        val files = HoloCache.list(this, kind)
        if (files.isEmpty()) {
            emptyNote()
            return
        }
        for (f in files.sortedBy { it.name }) {
            val it = Item(kind, f.name, f.length(), false, f, false)
            items.add(it)
            fileRow(it)
        }
    }
}

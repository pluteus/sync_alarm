package com.pluteus.syncalarm

import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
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
 */
class StorageActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStorageBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogStore.init(this)
        CloudFiles.init(this)
        binding = ActivityStorageBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.storageCloseBtn.setOnClickListener { finish() }
        render()
    }

    private fun fmtBytes(n: Long): String = when {
        n >= 1024 * 1024 -> "%.1f MB".format(n / 1024.0 / 1024.0)
        n >= 1024 -> "%.1f KB".format(n / 1024.0)
        else -> "$n B"
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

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

    private fun fileRow(
        name: String,
        size: Long,
        badge: String?,
        onReupload: (() -> Unit)?,
        onDelete: () -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, dp(7))
        }
        val nm = TextView(this).apply {
            text = name
            textSize = 13.5f
            setTextColor(ContextCompat.getColor(this@StorageActivity, R.color.text))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(nm)
        val sz = TextView(this).apply {
            text = fmtBytes(size)
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@StorageActivity, R.color.muted))
            setPadding(dp(6), 0, 0, 0)
        }
        row.addView(sz)
        if (badge != null) {
            val bd = TextView(this).apply {
                text = badge
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@StorageActivity, R.color.muted))
                setPadding(dp(8), 0, 0, 0)
            }
            row.addView(bd)
        }
        if (onReupload != null) {
            val up = Button(this).apply {
                text = "再アップロード"
                textSize = 13f
                minWidth = 0
                setOnClickListener {
                    binding.storageStatus.text = "「" + name + "」をアップロード中…"
                    onReupload()
                }
            }
            row.addView(up)
        }
        val del = Button(this).apply {
            text = "削除"
            textSize = 13f
            minWidth = 0
            setOnClickListener {
                AlertDialog.Builder(this@StorageActivity)
                    .setMessage("「" + name + "」をこの端末から削除しますか？")
                    .setPositiveButton("削除") { _, _ -> onDelete() }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
        }
        row.addView(del)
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
                fileRow(
                    name = name,
                    size = if (f.exists()) f.length() else 0,
                    badge = if (isLocal) "端末内" else null,
                    onReupload = if (isLocal) {
                        { CloudFiles.reupload(this, name) }
                    } else null,
                    onDelete = {
                        try { f.delete() } catch (e: Exception) { }
                        if (isLocal) Prefs.removeLocalFile(this, name)
                        LogStore.add("読込", "「" + name + "」をストレージから削除しました")
                        render()
                    }
                )
            }
        }

        // モデル（VRM）・モーション（VRMA）：files/holo-cache/
        sectionTitle("🧍 モデル（VRM）")
        renderHoloKind("vrm")
        sectionTitle("💃 モーション（VRMA）")
        renderHoloKind("vrma")
    }

    private fun renderHoloKind(kind: String) {
        val files = HoloCache.list(this, kind)
        if (files.isEmpty()) {
            emptyNote()
            return
        }
        for (f in files) {
            fileRow(
                name = f.name,
                size = f.length(),
                badge = null,
                onReupload = null,
                onDelete = {
                    try { f.delete() } catch (e: Exception) { }
                    LogStore.add("読込", "「" + f.name + "」をストレージから削除しました")
                    render()
                }
            )
        }
    }
}

package com.pluteus.syncalarm

import android.content.Intent
import android.graphics.Typeface
import android.media.MediaPlayer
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
import androidx.lifecycle.lifecycleScope
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.SetOptions
import com.pluteus.syncalarm.databinding.ActivityStorageBinding
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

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

    companion object {
        // ✕で画面を閉じてもBGM再生を続けるため、再生状態はアクティビティより長生きさせる
        private var previewPlayer: MediaPlayer? = null
        private var previewingName: String = ""
        private var playlistPlayer: MediaPlayer? = null
        private var playlist: List<Item> = emptyList()
        private var playlistPlaying = false
        private var playlistFails = 0

        /** 再生状態が変わったときに画面側へ知らせる（表示中のときだけ設定される）。 */
        private var onPlaylistUi: (() -> Unit)? = null

        private fun isPlaylistPlaying(): Boolean = playlistPlaying
        private fun previewing(): String = previewingName

        private fun stopPreview() {
            try { previewPlayer?.stop() } catch (e: Exception) { }
            try { previewPlayer?.release() } catch (e: Exception) { }
            previewPlayer = null
            previewingName = ""
        }

        private fun stopPlaylist() {
            playlistPlaying = false
            releasePlaylistPlayer()
            onPlaylistUi?.invoke()
        }

        private fun releasePlaylistPlayer() {
            try { playlistPlayer?.stop() } catch (e: Exception) { }
            try { playlistPlayer?.release() } catch (e: Exception) { }
            playlistPlayer = null
        }

        private fun startPlaylist(list: List<Item>) {
            stopPreview()
            playlist = list
            playlistPlaying = true
            playlistFails = 0
            playNextBgm()
        }

        private fun playNextBgm() {
            if (!playlistPlaying) return
            releasePlaylistPlayer()
            val item = playlist.random()
            try {
                val mp = MediaPlayer()
                mp.setDataSource(item.file.absolutePath)
                mp.setOnCompletionListener { playNextBgm() }
                mp.setOnErrorListener { _, _, _ ->
                    playlistFails++
                    if (playlistFails <= playlist.size) playNextBgm() else stopPlaylist()
                    true
                }
                mp.prepare()
                mp.start()
                playlistPlayer = mp
                playlistFails = 0
            } catch (e: Exception) {
                playlistFails++
                if (playlistFails <= playlist.size) playNextBgm() else stopPlaylist()
            }
        }

        /** プレビュー開始。戻り値：1=再生開始、0=同じ曲タップで停止、-1=失敗 */
        private fun startPreview(item: Item): Int {
            stopPlaylist()
            if (previewingName == item.name) {
                stopPreview()
                return 0
            }
            stopPreview()
            return try {
                val mp = MediaPlayer()
                mp.setDataSource(item.file.absolutePath)
                mp.setOnCompletionListener { stopPreview() }
                mp.prepare()
                mp.start()
                previewPlayer = mp
                previewingName = item.name
                1
            } catch (e: Exception) {
                -1
            }
        }
    }

    override fun onDestroy() {
        onPlaylistUi = null // 再生自体は止めない（✕で閉じても続ける）
        super.onDestroy()
    }

    private fun syncBgmUi() {
        binding.storageBgmBtn.text = if (isPlaylistPlaying()) "⏹ BGM停止" else "🎵 BGM再生"
    }

    private fun toggleBgmPlay() {
        if (isPlaylistPlaying()) {
            stopPlaylist()
            binding.storageStatus.text = "BGM再生を停止しました"
            return
        }
        val selBgm = items.filter { selected.contains(keyOf(it.kind, it.name)) && it.kind == "bgm" }
        val list = if (selBgm.isNotEmpty()) selBgm else items.filter { it.kind == "bgm" }
        if (list.isEmpty()) {
            binding.storageStatus.text = "再生できるBGMがありません"
            return
        }
        startPlaylist(list)
        syncBgmUi()
        binding.storageStatus.text = "BGMをランダム再生中（" + list.size + "曲）… もう一度押すと停止します"
    }

    private fun previewBgm(item: Item) {
        when (startPreview(item)) {
            1 -> { }
            0 -> binding.storageStatus.text = "プレビューを停止しました（鳴動曲: " + item.name + "）"
            else -> binding.storageStatus.text = "プレビュー再生に失敗しました: " + item.name
        }
    }

    /** ファイル名タップ：曲＝プレビュー再生＋鳴動曲にセット／モデル＝キャラ変更／モーション＝モーション変更 */
    private fun tapItem(item: Item) {
        val uid = Repo.uid()
        when (item.kind) {
            "bgm" -> {
                if (uid != null) {
                    val value = if (item.local) "local:" + item.name else item.name
                    lifecycleScope.launch {
                        try {
                            Repo.settingsDoc(uid)?.set(
                                mapOf(
                                    "trackName" to value,
                                    "trackUpdatedBy" to Prefs.deviceName(this@StorageActivity),
                                    "trackUpdatedAt" to FieldValue.serverTimestamp()
                                ),
                                SetOptions.merge()
                            )?.await()
                        } catch (e: Exception) { }
                    }
                }
                previewBgm(item)
                if (previewing() == item.name) {
                    binding.storageStatus.text = "鳴動曲にセットしました（プレビュー再生中。もう一度タップで停止）: " + item.name
                }
            }
            "vrm" -> {
                if (uid == null) return
                lifecycleScope.launch {
                    try {
                        Repo.writeHoloSettings(uid, mapOf("holoModel" to item.name), Prefs.deviceName(this@StorageActivity))
                        val data = Repo.holoDoc(uid)?.get()?.await()?.data
                        if (data?.get("active") == true) {
                            Repo.holoDoc(uid)?.set(mapOf("model" to item.name, "updatedAt" to FieldValue.serverTimestamp()), SetOptions.merge())?.await()
                        }
                        binding.storageStatus.text = "モデルを変更しました: " + item.name
                    } catch (e: Exception) {
                        binding.storageStatus.text = "モデル変更に失敗しました: " + item.name
                    }
                }
            }
            "vrma" -> {
                if (uid == null) return
                lifecycleScope.launch {
                    try {
                        val doc = Repo.holoDoc(uid) ?: return@launch
                        val data = doc.get().await().data
                        val curSeq = ((data?.get("motion") as? Map<*, *>)?.get("seq") as? Number)?.toLong() ?: 0L
                        if (data?.get("active") == true) {
                            doc.set(
                                mapOf(
                                    "motion" to mapOf("name" to item.name, "startedAtMs" to (System.currentTimeMillis() + 300), "seq" to (curSeq + 1)),
                                    "prep" to null,
                                    "updatedAt" to FieldValue.serverTimestamp()
                                ),
                                SetOptions.merge()
                            ).await()
                            binding.storageStatus.text = "モーションを変更しました: " + item.name
                        } else {
                            val (model, _, flip) = Repo.fetchHoloSettings(uid)
                            val pan = 0.0
                            val curView = data?.get("view") as? Map<*, *>
                            val offX = (curView?.get("offX") as? Number)?.toDouble() ?: 0.0
                            val offZ = (curView?.get("offZ") as? Number)?.toDouble() ?: 0.0
                            val camDist = (curView?.get("camDist") as? Number)?.toDouble() ?: 0.0
                            doc.set(
                                mapOf(
                                    "active" to true,
                                    "model" to (model ?: "AliciaSolid.vrm"),
                                    "flip" to flip,
                                    "motion" to mapOf("name" to item.name, "startedAtMs" to (System.currentTimeMillis() + 300), "seq" to 1L),
                                    "prep" to null,
                                    "view" to mapOf("rotY" to 0.0, "camDist" to camDist, "pan" to pan, "offX" to offX, "offZ" to offZ, "fov" to 32.0, "topFov" to ((curView?.get("topFov") as? Number)?.toDouble() ?: 32.0), "scale" to 1.0),
                                    "viewBy" to Prefs.deviceId(this@StorageActivity),
                                    "startedBy" to Prefs.deviceName(this@StorageActivity),
                                    "updatedAt" to FieldValue.serverTimestamp()
                                ),
                                SetOptions.merge()
                            ).await()
                            binding.storageStatus.text = "モーションを変更して表示を開始しました: " + item.name
                            startActivity(Intent(this@StorageActivity, HoloActivity::class.java))
                        }
                    } catch (e: Exception) {
                        binding.storageStatus.text = "モーション変更に失敗しました: " + item.name
                    }
                }
            }
        }
    }

    private fun keyOf(kind: String, name: String) = "$kind|$name"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogStore.init(this)
        CloudFiles.init(this)
        binding = ActivityStorageBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.storageCloseBtn.setOnClickListener { finish() }
        binding.storageBgmBtn.setOnClickListener { toggleBgmPlay() }
        binding.storageReupBtn.setOnClickListener { reuploadSelected() }
        binding.storageDelBtn.setOnClickListener { deleteSelected() }
        onPlaylistUi = { syncBgmUi() }
        syncBgmUi()
        if (isPlaylistPlaying()) binding.storageStatus.text = "BGMをランダム再生中… もう一度押すと停止します"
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

    // セクション見出しの全選択チェックボックスと、各行のチェックボックスの対応表
    private val secHeads = mutableMapOf<String, CheckBox>()
    private val secRows = mutableMapOf<String, MutableList<CheckBox>>()

    private fun sectionTitle(text: String, kind: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(6))
        }
        val head = CheckBox(this).apply {
            setOnCheckedChangeListener { _, checked ->
                val rows = secRows[kind].orEmpty()
                for (r in rows) if (r.isChecked != checked) r.isChecked = checked
                syncSecHead(kind)
            }
        }
        secHeads[kind] = head
        row.addView(head)
        val tv = TextView(this).apply {
            this.text = text
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@StorageActivity, R.color.text))
        }
        row.addView(tv)
        binding.storageContainer.addView(row)
    }

    /** 見出しの全選択チェックボックスの状態を、そのセクションの行の選択に合わせる。 */
    private fun syncSecHead(kind: String) {
        val head = secHeads[kind] ?: return
        val rows = secRows[kind].orEmpty()
        head.isChecked = rows.isNotEmpty() && rows.all { it.isChecked }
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
                syncSecHead(item.kind)
                updateHeadBtns()
            }
        }
        secRows.getOrPut(item.kind) { mutableListOf() }.add(cb)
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
            setOnClickListener { tapItem(item) }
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
        secHeads.clear()
        secRows.clear()

        // 曲（BGM）：files/bgm/
        sectionTitle("🎵 曲（BGM）", "bgm")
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
        sectionTitle("🧍 モデル（VRM）", "vrm")
        renderHoloKind("vrm")
        sectionTitle("💃 モーション（VRMA）", "vrma")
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

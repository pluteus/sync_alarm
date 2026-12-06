package com.pluteus.syncalarm

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * 起動時に Google Drive の公開フォルダを監視し、新しい APK があればインストールを促す。
 * APK のファイル名にはバージョン番号を含める約束（例: sync-alarm-3.13.apk）。
 * 取得・解析に失敗したら静かに何もしない（通常の起動を妨げない）。
 */
object UpdateChecker {
    private const val FOLDER_ID = "1ihZUiC7i5BtqyaiV8rhmOG2p1UqeRw5w"

    private data class ApkInfo(val name: String, val id: String, val ver: List<Int>)

    private fun parseVersion(s: String): List<Int>? {
        val m = Regex("""(\d+)\.(\d+)(?:\.(\d+))?""").find(s) ?: return null
        return listOf(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toIntOrNull() ?: 0)
    }

    private fun verText(v: List<Int>): String =
        if (v.size >= 3 && v[2] != 0) "${v[0]}.${v[1]}.${v[2]}" else "${v[0]}.${v[1]}"

    private fun cmp(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (d != 0) return d
        }
        return 0
    }

    suspend fun check(ctx: Context) {
        val found = withContext(Dispatchers.IO) { fetchLatest() } ?: return
        // 現在のバージョンは PackageManager から取る（このプロジェクトでは BuildConfig を生成していない）
        val curName = try {
            @Suppress("DEPRECATION")
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        } catch (e: Exception) {
            null
        }
        val cur = curName?.let { parseVersion(it) } ?: return
        if (cmp(found.ver, cur) <= 0) return
        val verStr = verText(found.ver)
        if (Prefs.updatePrompted(ctx) == verStr) return // 同じバージョンでは一度だけ促す
        Prefs.setUpdatePrompted(ctx, verStr)
        LogStore.add("読込", "新しいAPK $verStr を検出しました")
        AlertDialog.Builder(ctx)
            .setTitle("アップデートがあります")
            .setMessage("新しいバージョン $verStr（${found.name}）が見つかりました。ダウンロードを開きますか？\n開いた先でAPKをダウンロードし、タップするとインストールできます。")
            .setPositiveButton("開く") { _, _ ->
                try {
                    ctx.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://drive.google.com/uc?export=download&id=" + found.id))
                    )
                } catch (e: Exception) {
                }
            }
            .setNegativeButton("あとで", null)
            .show()
    }

    private fun fetchLatest(): ApkInfo? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://drive.google.com/embeddedfolderview?id=$FOLDER_ID#grid").openConnection() as HttpURLConnection).apply {
                connectTimeout = 12000
                readTimeout = 12000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) SyncAlarmUpdateCheck")
            }
            if (conn.responseCode !in 200..299) return null
            val html = conn.inputStream.bufferedReader().use { it.readText() }
            // フォルダ一覧HTMLをエントリごとに分け、.apk のファイル名と file/d/ のIDを拾う
            var best: ApkInfo? = null
            for (chunk in html.split("flip-entry")) {
                val name = Regex("""([^<>"]{1,120}\.apk)""").find(chunk)?.groupValues?.get(1)?.trim() ?: continue
                val id = Regex("""file/d/([A-Za-z0-9_-]{10,})""").find(chunk)?.groupValues?.get(1) ?: continue
                val ver = parseVersion(name) ?: continue
                val info = ApkInfo(name, id, ver)
                if (best == null || cmp(ver, best!!.ver) > 0) best = info
            }
            best
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}

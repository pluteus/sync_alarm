package com.pluteus.syncalarm

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 起動時に Google Drive の公開フォルダを監視し、新しい APK があればインストールを促す。
 * 更新用ファイルは app-debug.apk（同名が複数あれば更新日時が最新のもの）。
 * 取得・解析に失敗したら静かに何もしない（通常の起動を妨げない）。
 */
object UpdateChecker {
    private const val FOLDER_ID = "1ihZUiC7i5BtqyaiV8rhmOG2p1UqeRw5w"

    /**
     * このソースの編集日時（epoch ms）。リリースのたびに更新する。
     * Drive上のAPKのタイムスタンプがこれ以前なら、そのAPKは現在のソースより
     * 古い（または同じ）ので「最新」と誤認しないための判定に使う。
     */
    private const val SOURCE_EDIT_MS = 1796986300000L // 2026-12-11 19:51 JST
    private const val TARGET_NAME = "app-debug.apk"

    private data class ApkInfo(val id: String, val modifiedText: String, val modifiedMs: Long, val version: String? = null)

    /** 現在のバージョン表示（例："3.34 (55)"）。 */
    fun currentVersion(ctx: Context): String = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        @Suppress("DEPRECATION")
        "${pi.versionName} (${pi.versionCode})"
    } catch (e: Exception) {
        "?"
    }

    private fun currentVersionName(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
    } catch (e: Exception) {
        "0"
    }

    /** バージョン文字列（"3.40"等）の数値比較。a が b より新しければ true。 */
    private fun isNewerVersion(a: String, b: String): Boolean {
        val pa = a.split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    sealed class ManualResult {
        data class Failed(val reason: String) : ManualResult()
        data class UpToDate(val modifiedText: String) : ManualResult()
        data class Available(val id: String, val modifiedText: String) : ManualResult()
    }

    /** 設定の「更新」タブからの手動確認（促し済みでも結果を返す）。 */
    suspend fun checkManual(ctx: Context): ManualResult {
        val (found, reason) = withContext(Dispatchers.IO) { fetchLatest() }
        if (found == null) {
            LogStore.add("エラー", "更新確認に失敗しました：" + reason)
            return ManualResult.Failed(reason)
        }
        if (found.version != null) {
            val cur = currentVersionName(ctx)
            LogStore.add("読込", "更新確認：DriveのAPKバージョン=" + found.version + " / 現在=" + cur)
            return if (isNewerVersion(found.version, cur)) {
                ManualResult.Available(found.id, "v" + found.version)
            } else {
                ManualResult.UpToDate("v" + found.version)
            }
        }
        // バージョン無しAPKはタイムスタンプで判定（ソース編集日時＋10分以前なら古い／同じ）
        val fmt = java.text.SimpleDateFormat("MM/dd HH:mm", java.util.Locale.JAPAN)
        LogStore.add(
            "読込",
            "更新確認：DriveのAPK更新日時=" + found.modifiedText +
                "（解釈: " + (if (found.modifiedMs > 0) fmt.format(java.util.Date(found.modifiedMs)) else "不明") +
                "）/ ソース編集日時=" + fmt.format(java.util.Date(SOURCE_EDIT_MS))
        )
        if (found.modifiedMs > 0 && found.modifiedMs <= SOURCE_EDIT_MS + 10 * 60 * 1000L) {
            return ManualResult.UpToDate(found.modifiedText)
        }
        return ManualResult.Available(found.id, found.modifiedText)
    }

    fun openDownload(ctx: Context, id: String) {
        try {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://drive.google.com/uc?export=download&id=" + id))
            )
        } catch (e: Exception) {
        }
    }

    suspend fun check(ctx: Context) {
        val (found, reason) = withContext(Dispatchers.IO) { fetchLatest() }
        if (found == null) {
            LogStore.add("エラー", "更新確認に失敗しました：" + reason)
            return
        }
        val key = found.id + "|" + found.modifiedText
        if (Prefs.updatePrompted(ctx) == key) return // 同じファイルでは一度だけ促す
        if (found.version != null) {
            // バージョン付きAPKはバージョン番号で正確に判定する
            if (!isNewerVersion(found.version, currentVersionName(ctx))) return
        } else if (found.modifiedMs > 0 && found.modifiedMs <= SOURCE_EDIT_MS + 10 * 60 * 1000L) {
            // APKのタイムスタンプがソース編集日時＋10分以前なら古い（または同じ）ので促さない
            return
        }
        Prefs.setUpdatePrompted(ctx, key)
        LogStore.add("読込", "新しいAPK（app-debug.apk）を検出しました")
        AlertDialog.Builder(ctx)
            .setTitle("アップデートがあります")
            .setMessage("新しい app-debug.apk が見つかりました。ダウンロードを開きますか？\n開いた先でAPKをダウンロードし、タップするとインストールできます。")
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

    /** フォルダ一覧HTMLから app-debug.apk の最新エントリを拾う。失敗時は理由も返す（ログ用）。 */
    private fun fetchLatest(): Pair<ApkInfo?, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://drive.google.com/embeddedfolderview?id=$FOLDER_ID#grid").openConnection() as HttpURLConnection).apply {
                connectTimeout = 12000
                readTimeout = 12000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) SyncAlarmUpdateCheck")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                setRequestProperty("Cookie", "CONSENT=YES+cb.20240101-01-p0.en+FX+1")
            }
            val code = conn.responseCode
            if (code !in 200..299) return null to "HTTP $code（" + conn.url.host + "）"
            val html = conn.inputStream.bufferedReader().use { it.readText() }
            var best: ApkInfo? = null
            var entries = 0
            val apkNames = mutableListOf<String>()
            // エントリは id="entry-<ファイルID>" から始まる（"flip-entry" で割ると
            // クラス名の途中でも割れてしまい、名前とIDが別チャンクになる）
            for (chunk in html.split("id=\"entry-").drop(1)) {
                entries++
                val id = Regex("""^([A-Za-z0-9_-]+)""").find(chunk)?.groupValues?.get(1) ?: continue
                val name = Regex("""flip-entry-title">([^<]+)<""").find(chunk)?.groupValues?.get(1)?.trim() ?: continue
                if (!name.endsWith(".apk")) continue
                apkNames.add(name)
                val modText = Regex("""flip-entry-last-modified"><div>([^<]+)</div>""").find(chunk)?.groupValues?.get(1)?.trim() ?: ""
                val ver = Regex("""^sync-alarm-(\d+\.\d+(?:\.\d+)?)\.apk$""").find(name)?.groupValues?.get(1)
                if (ver == null && name != TARGET_NAME) continue
                val info = ApkInfo(id, modText, parseModified(modText), ver)
                val cur = best
                best = when {
                    cur == null -> info
                    // バージョン付きを優先し、その中では新しいバージョンを選ぶ
                    info.version != null && cur.version == null -> info
                    info.version != null && cur.version != null ->
                        if (isNewerVersion(info.version, cur.version)) info else cur
                    info.version == null && cur.version != null -> cur
                    else -> if (info.modifiedMs > cur.modifiedMs) info else cur
                }
            }
            if (best == null) {
                val host = conn.url.host
                null to "app-debug.apk が見つかりません（HTTP $code, $host, HTML ${html.length}文字, エントリ${entries}件, APK: " +
                    (if (apkNames.isEmpty()) "なし" else apkNames.joinToString(",")) + "）"
            } else {
                best to ""
            }
        } catch (e: Exception) {
            null to (e.javaClass.simpleName + ": " + (e.message ?: ""))
        } finally {
            conn?.disconnect()
        }
    }

    /** 一覧の「最終更新」表記（"3:19 pm"=今日 / "Yesterday" / "Dec 10, 2026" など）をミリ秒に直す。解釈できなければ0。 */
    private fun parseModified(text: String): Long {
        val t = text.replace('\u202F', ' ').replace('\u00A0', ' ').trim()
        if (t.isEmpty()) return 0
        try {
            val timeM = Regex("""^(\d{1,2}):(\d{2})\s*([aApP])[mM]$""").find(t)
            if (timeM != null) {
                var h = timeM.groupValues[1].toInt() % 12
                if (timeM.groupValues[3].equals("p", true)) h += 12
                val cal = Calendar.getInstance()
                cal.set(Calendar.HOUR_OF_DAY, h)
                cal.set(Calendar.MINUTE, timeM.groupValues[2].toInt())
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                // 時刻のみの表記は「今日」とは限らない。未来になるなら前日のこと
                if (cal.timeInMillis > System.currentTimeMillis() + 5 * 60 * 1000L) {
                    cal.add(Calendar.DAY_OF_YEAR, -1)
                }
                return cal.timeInMillis
            }
            if (t.equals("Yesterday", true)) {
                val cal = Calendar.getInstance()
                cal.add(Calendar.DAY_OF_YEAR, -1)
                return cal.timeInMillis
            }
            for (fmt in listOf("MMM d, yyyy", "MMM d", "M/d/yy", "M/d/yyyy")) {
                try {
                    val d = SimpleDateFormat(fmt, Locale.US).parse(t) ?: continue
                    if (fmt == "MMM d") {
                        val cal = Calendar.getInstance()
                        cal.time = d
                        cal.set(Calendar.YEAR, Calendar.getInstance().get(Calendar.YEAR))
                        return cal.timeInMillis
                    }
                    return d.time
                } catch (e: Exception) {
                    // 次の形式を試す
                }
            }
        } catch (e: Exception) {
            // 解釈できなければ0を返す
        }
        return 0
    }
}

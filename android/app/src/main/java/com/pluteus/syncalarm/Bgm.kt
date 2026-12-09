package com.pluteus.syncalarm

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer

/**
 * 鳴動曲（man_in_the_mirror の BGM）。
 * - 一覧：https://pluteus.github.io/man_in_the_mirror/bgm.txt（1行＝「ファイル名,作者,URL」）
 * - 実ファイル：同サイトの bgm/ フォルダ内（ファイル名は NFC 正規化＋URLエンコードして参照。
 *   本家アプリの assetPath と同じ規則）
 * - 指定された曲は端末内 files/bgm/ にダウンロードしておき、鳴動時に再生する。
 *   端末内に見つからない場合は RingService 側でデフォルトのビープ音にフォールバックする。
 */
object Bgm {
    const val LIST_URL = "https://pluteus.github.io/man_in_the_mirror/bgm.txt"
    const val BASE_URL = "https://pluteus.github.io/man_in_the_mirror/bgm/"

    data class Entry(val file: String, val author: String, val url: String = "")

    /** 直近に取得した曲リスト（ダウンロード時のログに作者・出典を出すために保持）。 */
    @Volatile
    private var lastEntries: List<Entry> = emptyList()

    /** ログ用：曲の作者・出典元リンク（リストに情報がある場合のみ）。 */
    fun infoSuffix(name: String): String {
        val e = lastEntries.firstOrNull { it.file == name } ?: return ""
        val parts = mutableListOf<String>()
        if (e.author.isNotEmpty()) parts.add("作者：" + e.author)
        if (e.url.isNotEmpty()) parts.add("出典：" + e.url)
        return if (parts.isEmpty()) "" else "（" + parts.joinToString("／") + "）"
    }

    fun dir(ctx: Context): File = File(ctx.filesDir, "bgm").apply { mkdirs() }

    /** 端末内ファイル（P2P同期）の選択値は "local:ファイル名"。実ファイルは裸の名前で保存する。 */
    fun isLocal(name: String): Boolean = name.startsWith("local:")

    fun bare(name: String): String = if (isLocal(name)) name.substring(6) else name

    fun file(ctx: Context, name: String): File = File(dir(ctx), File(bare(name)).name)

    fun exists(ctx: Context, name: String): Boolean {
        if (name.isEmpty()) return false
        val f = file(ctx, name)
        return f.exists() && f.length() > 0
    }

    fun urlFor(name: String): String =
        BASE_URL + Uri.encode(Normalizer.normalize(name, Normalizer.Form.NFC))

    private fun listCacheFile(ctx: Context): File = File(dir(ctx), "list-cache.tsv")

    private fun saveListCache(ctx: Context, entries: List<Entry>) {
        try {
            listCacheFile(ctx).writeText(
                entries.joinToString("\n") { it.file + "\t" + it.author + "\t" + it.url },
                Charsets.UTF_8
            )
        } catch (e: Exception) { }
    }

    private fun loadListCache(ctx: Context): List<Entry> {
        val f = listCacheFile(ctx)
        if (!f.exists()) return emptyList()
        return try {
            f.readLines(Charsets.UTF_8).map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
                val p = line.split("\t")
                Entry(p.getOrNull(0)?.trim() ?: "", p.getOrNull(1)?.trim() ?: "", p.getOrNull(2)?.trim() ?: "")
            }.filter { it.file.isNotEmpty() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** 端末内にダウンロード済みの曲ファイル名一覧（キャッシュファイルと一時ファイルを除く）。 */
    fun downloadedNames(ctx: Context): List<String> =
        dir(ctx).listFiles()
            ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".tmp") && it.name != "list-cache.tsv" }
            ?.map { it.name }
            ?: emptyList()

    /**
     * 曲リストを取得する。オンライン時は取得して端末内に保存する。
     * オフライン時は、前回取得したリスト＋ダウンロード済みの曲を返す（ダウンロード済みの曲は選べる）。
     */
    suspend fun fetchList(ctx: Context): List<Entry> = withContext(Dispatchers.IO) {
        val remote = try {
            val conn = URL(LIST_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
                val p = line.split(",")
                Entry(p.getOrNull(0)?.trim() ?: "", p.getOrNull(1)?.trim() ?: "", p.getOrNull(2)?.trim() ?: "")
            }.filter { it.file.isNotEmpty() }
        } catch (e: Exception) {
            emptyList()
        }
        if (remote.isNotEmpty()) {
            saveListCache(ctx, remote)
            lastEntries = remote
            return@withContext remote
        }
        val merged = loadListCache(ctx).toMutableList()
        for (name in downloadedNames(ctx)) {
            if (merged.none { it.file == name }) merged.add(Entry(name, ""))
        }
        lastEntries = merged
        merged
    }

    /** 曲ファイルを端末内にダウンロードする（既にあれば何もしない）。成功で true。 */
    suspend fun ensureDownloaded(ctx: Context, name: String): Boolean = withContext(Dispatchers.IO) {
        if (name.isEmpty()) return@withContext false
        if (lastEntries.isEmpty()) lastEntries = loadListCache(ctx)
        if (exists(ctx, name)) return@withContext true
        // 端末内ファイルは曲サーバーに無いのでダウンロードしない（クラウド同期で届く）
        if (isLocal(name)) return@withContext false
        val tmp = File(dir(ctx), File(name).name + ".tmp")
        try {
            val conn = URL(urlFor(name)).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            if (tmp.length() > 0) {
                tmp.renameTo(file(ctx, name))
                val ok = exists(ctx, name)
                if (ok) LogStore.add("読込", "曲「" + name + "」をダウンロードしました" + infoSuffix(name))
                ok
            } else {
                tmp.delete()
                LogStore.add("エラー", "曲「" + name + "」のダウンロードに失敗しました")
                false
            }
        } catch (e: Exception) {
            try { tmp.delete() } catch (e2: Exception) { }
            LogStore.add("エラー", "曲「" + name + "」のダウンロードに失敗しました")
            false
        }
    }
}

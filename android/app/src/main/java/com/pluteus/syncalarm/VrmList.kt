package com.pluteus.syncalarm

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * man_in_the_mirror の VRMモデル一覧（vrm.txt）を取得する。
 * 取得できたら端末内にキャッシュし、失敗したらキャッシュを使う（BGMリストと同じ考え方）。
 * サムネイルは VRMちゃんと！と同じく「モデルと同名の .png」（vrm/ フォルダ内）。
 */
object VrmList {
    private const val LIST_URL = "https://pluteus.github.io/man_in_the_mirror/vrm.txt"
    const val BASE = "https://pluteus.github.io/man_in_the_mirror/vrm/"

    private fun cacheFile(ctx: Context): File = File(ctx.filesDir, "vrm-list-cache.txt")

    private fun parse(text: String): List<String> =
        text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            .map { (it.split(",")[0] ?: "").trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }

    suspend fun fetch(ctx: Context): List<String> = withContext(Dispatchers.IO) {
        try {
            val conn = URL(LIST_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 15000
            conn.setRequestProperty("Cache-Control", "no-cache")
            conn.connect()
            if (conn.responseCode == 200) {
                val text = conn.inputStream.bufferedReader().readText()
                val list = parse(text)
                if (list.isNotEmpty()) {
                    try { cacheFile(ctx).writeText(text) } catch (e: Exception) { }
                    return@withContext list
                }
            }
        } catch (e: Exception) { }
        try {
            val f = cacheFile(ctx)
            if (f.exists()) return@withContext parse(f.readText())
        } catch (e: Exception) { }
        emptyList()
    }

    /** サムネイル画像のURL（モデルファイル名の .vrm を .png に替えたもの）。 */
    fun thumbUrl(modelFile: String): String =
        BASE + java.net.URLEncoder.encode(
            modelFile.replace(Regex("(?i)\\.vrm$"), "") + ".png", "UTF-8"
        ).replace("+", "%20")
}

package com.pluteus.syncalarm

import android.content.Context
import android.net.Uri
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * ホログラム表示で使うモデル（VRM）とモーション（VRMA）の端末内キャッシュ。
 * HoloActivity の WebView が man_in_the_mirror のファイルを読むときに割り込んで
 * ここへ保存し、次回からはここから返す（PWA版の Cache Storage と同じ考え方）。
 * ストレージ画面から一覧・削除できるようにするための実ファイル置き場でもある。
 */
object HoloCache {
    const val BASE = "https://pluteus.github.io/man_in_the_mirror/"

    fun dir(ctx: Context, kind: String): File =
        File(File(ctx.filesDir, "holo-cache"), kind).apply { mkdirs() }

    /** 対象URLか（.vrm / .vrma の実ファイルと一覧テキストを扱う）。 */
    fun kindOf(url: String): String? {
        val clean = url.substringBefore("?")
        return when {
            clean.startsWith(BASE + "vrm/") && clean.endsWith(".vrm") -> "vrm"
            clean.startsWith(BASE + "vrma/") && clean.endsWith(".vrma") -> "vrma"
            clean == BASE + "vrm.txt" || clean == BASE + "vrma.txt" || clean == BASE + "bgm.txt" -> "list"
            else -> null
        }
    }

    /** CDNのJSライブラリURL → APK同梱アセットのパス（オフライン表示用）。 */
    fun libAssetOf(url: String): String? {
        val clean = url.substringBefore("?")
        return when {
            clean.endsWith("/three@0.180.0/build/three.module.js") -> "lib/three.module.js"
            clean.endsWith("/three@0.180.0/examples/jsm/loaders/GLTFLoader.js") -> "lib/loaders/GLTFLoader.js"
            clean.endsWith("/three@0.180.0/examples/jsm/utils/BufferGeometryUtils.js") -> "lib/utils/BufferGeometryUtils.js"
            clean.contains("/@pixiv/three-vrm@") && clean.endsWith("/lib/three-vrm.module.min.js") ->
                "lib/three-vrm.module.min.js"
            clean.contains("/@pixiv/three-vrm-animation@") && clean.endsWith("/lib/three-vrm-animation.module.js") ->
                "lib/three-vrm-animation.module.js"
            else -> null
        }
    }

    /**
     * WebViewのリクエスト割り込み共通処理。
     * JSライブラリはAPK同梱分を返し、モデル・モーションは端末内キャッシュ、
     * 一覧テキストはネットワーク優先（失敗時はキャッシュ）で返す。
     */
    fun intercept(ctx: Context, url: String): android.webkit.WebResourceResponse? {
        libAssetOf(url)?.let { asset ->
            return try {
                val res = android.webkit.WebResourceResponse(
                    "text/javascript", "utf-8", ctx.assets.open(asset))
                res.responseHeaders = mapOf("Access-Control-Allow-Origin" to "*")
                res
            } catch (e: Exception) {
                null
            }
        }
        val kind = kindOf(url) ?: return null
        return try {
            var f = fileFor(ctx, kind, url)
            if (kind == "list") {
                // 一覧は新しいものを優先し、取れなければキャッシュを使う
                val fresh = download(ctx, kind, url)
                if (fresh != null) f = fresh
                if (!f.exists() || f.length() <= 0) return null
            } else if (!f.exists() || f.length() <= 0) {
                f = download(ctx, kind, url) ?: return null
            }
            val mime = if (kind == "list") "text/plain" else "application/octet-stream"
            val res = android.webkit.WebResourceResponse(
                mime, if (kind == "list") "utf-8" else null, java.io.FileInputStream(f))
            res.responseHeaders = mapOf("Access-Control-Allow-Origin" to "*")
            res
        } catch (e: Exception) {
            null // 失敗したら通常のネットワーク読み込みに任せる
        }
    }

    fun fileFor(ctx: Context, kind: String, url: String): File {
        val raw = url.substringBefore("?").substringAfterLast("/")
        val name = File(Uri.decode(raw)).name
        return File(dir(ctx, kind), name)
    }

    /** モデルのサムネイル（同名 .png）の保存先。 */
    fun thumbFile(ctx: Context, modelFile: String): File {
        val raw = modelFile.replace(Regex("(?i)\\.vrm$"), "") + ".png"
        return File(dir(ctx, "thumbs"), File(raw).name)
    }

    /** サムネイルをダウンロードして保存する。成功したらそのファイルを返す。 */
    fun downloadThumb(ctx: Context, modelFile: String): File? {
        val target = thumbFile(ctx, modelFile)
        if (target.exists() && target.length() > 0) return target
        val tmp = File(target.parentFile, target.name + ".tmp")
        return try {
            val conn = URL(VrmList.thumbUrl(modelFile)).openConnection() as HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 20000
            conn.instanceFollowRedirects = true
            conn.connect()
            if (conn.responseCode != 200) return null
            conn.inputStream.use { input ->
                tmp.outputStream().use { out -> input.copyTo(out) }
            }
            if (tmp.length() <= 0) {
                tmp.delete()
                return null
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return null
            }
            target
        } catch (e: Exception) {
            try { tmp.delete() } catch (e2: Exception) { }
            null
        }
    }

    fun list(ctx: Context, kind: String): List<File> =
        dir(ctx, kind).listFiles()
            ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".tmp") }
            ?.sortedBy { it.name }
            ?: emptyList()

    /** URLのファイルをダウンロードしてキャッシュへ保存する。成功したらそのファイルを返す。 */
    fun download(ctx: Context, kind: String, url: String): File? {
        val target = fileFor(ctx, kind, url)
        val tmp = File(target.parentFile, target.name + ".tmp")
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.instanceFollowRedirects = true
            conn.connect()
            if (conn.responseCode != 200) return null
            conn.inputStream.use { input ->
                tmp.outputStream().use { out -> input.copyTo(out) }
            }
            if (tmp.length() <= 0) {
                tmp.delete()
                return null
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return null
            }
            target
        } catch (e: Exception) {
            try { tmp.delete() } catch (e2: Exception) { }
            null
        }
    }
}

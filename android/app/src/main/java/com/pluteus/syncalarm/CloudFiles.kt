package com.pluteus.syncalarm

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Base64
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * 端末内ファイルのクラウド同期（鳴動曲）。PWA版と相互運用する。
 * ファイル本体は Firestore の users/{uid}/p2pFiles/{fileKey}/chunks/{番号} に
 * 600KB ずつ Base64 分割保存し、登録簿（p2pFiles/{fileKey}）に
 * {chunks, uploadId, size} が揃ったら他端末が復元できる。
 * 旧方式（WebRTCのP2P直接通信、Firebase Storage）は使わない。
 */
object CloudFiles {

    private const val KIND_BGM = "bgm"
    private const val CHUNK_SIZE = 600000 // 600KBずつ（Base64化しても1ドキュメント上限1MiBに収まる）

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO)
    private var appCtx: Context? = null

    /** 進捗・結果の表示用（MainActivity が設定画面の表示に結びつける）。 */
    var onStatus: ((String) -> Unit)? = null

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        LogStore.init(ctx)
    }

    private fun status(text: String) {
        mainHandler.post { onStatus?.invoke(text) }
        // ログにも残す（進捗％は0%のときだけ）
        if (!text.contains("中…") || text.contains("0%")) LogStore.add("転送", text)
    }

    private fun fs(): FirebaseFirestore = FirebaseFirestore.getInstance()

    private fun fileKey(kind: String, bare: String): String = kind + "_" + bare.replace("/", "_")

    /**
     * 端末内の曲を取り込む：アプリ内へコピーし、登録簿へ記録し、クラウドへ分割アップロードする。
     * 成功したら裸ファイル名を返す。
     */
    suspend fun registerLocalFile(ctx: Context, uri: Uri): String? {
        val u = Repo.uid() ?: return null
        val bare = queryDisplayName(ctx, uri) ?: return null
        val target = Bgm.file(ctx, "local:$bare")
        val tmp = File(Bgm.dir(ctx), target.name + ".tmp")
        val ok = try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            } ?: return null
            if (tmp.length() <= 0) {
                tmp.delete(); return null
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
            target.exists() && target.length() > 0
        } catch (e: Exception) {
            try { tmp.delete() } catch (e2: Exception) { }
            false
        }
        if (!ok) return null
        Prefs.addLocalFile(ctx, bare)
        fs().collection("users").document(u).collection("p2pFiles").document(fileKey(KIND_BGM, bare))
            .set(
                mapOf(
                    "kind" to KIND_BGM,
                    "name" to bare,
                    "size" to target.length(),
                    "from" to Prefs.deviceId(ctx),
                    "fromName" to Prefs.deviceName(ctx),
                    "at" to System.currentTimeMillis()
                )
            )
        scope.launch { uploadInternal(ctx, bare) }
        return bare
    }

    /** この端末にある端末内ファイルをクラウドへ分割アップロードする。 */
    private suspend fun uploadInternal(ctx: Context, bare: String) {
        val f = Bgm.file(ctx, "local:$bare")
        if (!f.exists()) return
        val uid = Repo.uid() ?: return
        try {
            val bytes = f.readBytes()
            val key = fileKey(KIND_BGM, bare)
            val fileDoc = fs().collection("users").document(uid).collection("p2pFiles").document(key)
            val chunksCol = fileDoc.collection("chunks")
            val uploadId = System.currentTimeMillis().toString() + "_" + (Math.random() * 1e6).toInt()
            val total = maxOf(1, (bytes.size + CHUNK_SIZE - 1) / CHUNK_SIZE)
            status("「" + bare + "」をアップロード中… 0%")
            for (i in 0 until total) {
                val from = i * CHUNK_SIZE
                val to = minOf(bytes.size, from + CHUNK_SIZE)
                val b64 = Base64.encodeToString(bytes.copyOfRange(from, to), Base64.NO_WRAP)
                chunksCol.document(i.toString()).set(mapOf("d" to b64, "u" to uploadId)).await()
                status("「" + bare + "」をアップロード中… " + ((i + 1) * 100 / total) + "%")
            }
            // 分割が全部そろってから登録簿を更新する（途中状態を他端末が読まないように）
            fileDoc.set(
                mapOf(
                    "chunks" to total,
                    "chunkSize" to CHUNK_SIZE,
                    "uploadId" to uploadId,
                    "type" to "",
                    "size" to bytes.size.toLong(),
                    "uploadedAt" to System.currentTimeMillis()
                ),
                SetOptions.merge()
            ).await()
            status("「" + bare + "」をアップロードしました")
        } catch (e: Exception) {
            status("「" + bare + "」のアップロードに失敗しました")
        }
    }

    /** 端末内ファイルをクラウドから復元する（既にあれば何もしない）。 */
    fun downloadBgm(ctx: Context, bare: String, onDone: (Boolean) -> Unit = {}) {
        if (Bgm.exists(ctx, "local:$bare")) {
            onDone(true)
            return
        }
        scope.launch {
            val ok = downloadInternal(ctx, bare)
            mainHandler.post { onDone(ok) }
        }
    }

    private suspend fun downloadInternal(ctx: Context, bare: String): Boolean {
        val uid = Repo.uid() ?: return false
        val key = fileKey(KIND_BGM, bare)
        val fileDoc = fs().collection("users").document(uid).collection("p2pFiles").document(key)
        try {
            val meta = fileDoc.get().await()
            val chunks = meta.getLong("chunks")?.toInt()
            if (chunks == null) {
                status("「" + bare + "」はまだアップロードされていません")
                LogStore.add("エラー", "「" + bare + "」はまだアップロードされていません（指定した端末でアップロードが終わるのを待ってください）")
                return false
            }
            val uploadId = meta.getString("uploadId") ?: ""
            status("「" + bare + "」をダウンロード中…")
            val chunksCol = fileDoc.collection("chunks")
            val out = ByteArrayOutputStream()
            for (i in 0 until chunks) {
                val cd = chunksCol.document(i.toString()).get().await()
                val d = cd.getString("d") ?: throw IllegalStateException("chunk")
                if (cd.getString("u") != uploadId) throw IllegalStateException("chunk")
                out.write(Base64.decode(d, Base64.NO_WRAP))
            }
            val target = Bgm.file(ctx, "local:$bare")
            val tmp = File(Bgm.dir(ctx), target.name + ".dl.tmp")
            tmp.writeBytes(out.toByteArray())
            if (target.exists()) target.delete()
            val ok = tmp.renameTo(target) && target.length() > 0
            if (ok) {
                Prefs.addLocalFile(ctx, bare)
                status("「" + bare + "」を受信しました")
            } else {
                status("「" + bare + "」の受信に失敗しました")
            }
            return ok
        } catch (e: Exception) {
            status("「" + bare + "」の受信に失敗しました")
            return false
        }
    }

    private fun queryDisplayName(ctx: Context, uri: Uri): String? {
        var name: String? = null
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0)
            }
        } catch (e: Exception) { }
        if (name.isNullOrEmpty()) name = uri.lastPathSegment?.substringAfterLast('/')
        return name?.replace("/", "_")?.takeIf { it.isNotEmpty() }
    }
}

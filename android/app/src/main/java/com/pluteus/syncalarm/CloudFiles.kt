package com.pluteus.syncalarm

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.storage.FirebaseStorage
import com.google.firebase.storage.StorageReference
import java.io.File

/**
 * 端末内ファイルのクラウド同期（鳴動曲）。PWA版と相互運用する。
 * ファイル本体は Firebase Storage の users/{uid}/files/bgm/{名前} に置き、
 * 登録簿は Firestore の users/{uid}/p2pFiles/{fileKey}（旧P2P方式から継続利用）。
 * 旧方式（WebRTCのP2P直接通信）は接続が不安定だったため廃止した。
 */
object CloudFiles {

    private const val KIND_BGM = "bgm"

    private val mainHandler = Handler(Looper.getMainLooper())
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

    private fun storageRef(kind: String, bare: String): StorageReference =
        FirebaseStorage.getInstance().getReference("users/" + Repo.uid() + "/files/" + kind + "/" + bare)

    /**
     * 端末内の曲を取り込む：アプリ内へコピーし、登録簿へ記録し、クラウドへアップロードする。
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
                    "at" to System.currentTimeMillis(),
                    "storagePath" to "users/" + u + "/files/" + KIND_BGM + "/" + bare
                )
            )
        uploadBgm(bare)
        return bare
    }

    /** この端末にある端末内ファイルをクラウドへアップロードする。 */
    fun uploadBgm(bare: String) {
        val ctx = appCtx ?: return
        val f = Bgm.file(ctx, "local:$bare")
        if (!f.exists()) return
        status("「" + bare + "」をアップロード中… 0%")
        storageRef(KIND_BGM, bare).putFile(Uri.fromFile(f))
            .addOnProgressListener { s ->
                if (s.totalByteCount > 0) {
                    status("「" + bare + "」をアップロード中… " + (s.bytesTransferred * 100 / s.totalByteCount) + "%")
                }
            }
            .addOnSuccessListener { status("「" + bare + "」をアップロードしました") }
            .addOnFailureListener { status("「" + bare + "」のアップロードに失敗しました") }
    }

    /** 端末内ファイルをクラウドからダウンロードする（既にあれば何もしない）。 */
    fun downloadBgm(ctx: Context, bare: String, onDone: (Boolean) -> Unit = {}) {
        if (Bgm.exists(ctx, "local:$bare")) {
            onDone(true)
            return
        }
        val dir = Bgm.dir(ctx)
        val tmp = File(dir, File(Bgm.file(ctx, "local:$bare").name + ".dl.tmp").name)
        val target = Bgm.file(ctx, "local:$bare")
        status("「" + bare + "」をダウンロード中…")
        storageRef(KIND_BGM, bare).getFile(tmp)
            .addOnSuccessListener {
                val ok = try {
                    if (target.exists()) target.delete()
                    tmp.renameTo(target) && target.length() > 0
                } catch (e: Exception) {
                    false
                }
                if (ok) {
                    Prefs.addLocalFile(ctx, bare)
                    status("「" + bare + "」を受信しました")
                } else {
                    status("「" + bare + "」の受信に失敗しました")
                }
                onDone(ok)
            }
            .addOnFailureListener {
                try { tmp.delete() } catch (e: Exception) { }
                status("「" + bare + "」の受信に失敗しました")
                onDone(false)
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

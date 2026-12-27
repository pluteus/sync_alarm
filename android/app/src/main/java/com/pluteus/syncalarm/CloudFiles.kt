package com.pluteus.syncalarm

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Base64
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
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
    private val uploading = mutableSetOf<String>() // アップロード中のファイル名（重複防止）
    private val watchers = mutableMapOf<String, ListenerRegistration>() // 登録簿の監視中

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

    /** Wi-Fi（または有線LAN）接続中か。モバイル回線では false。 */
    private fun isOnWifi(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } catch (e: Exception) {
            false
        }
    }

    /** Wi-Fiにつながるまで待つ（つながったら自動で続行する）。 */
    private suspend fun waitWifi(ctx: Context, bare: String, action: String) {
        if (isOnWifi(ctx)) return
        status("「" + bare + "」はWi-Fi接続待ちです（つながったら自動で" + action + "します）")
        while (!isOnWifi(ctx)) delay(3000)
    }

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

    /**
     * この端末にある端末内ファイルをクラウドへ分割アップロードする。
     * targets を指定すると、その端末だけが自動受信する。wifiOnly のときは
     * 送信側もWi-Fi接続まで待ち、受信側もWi-Fi接続時にだけ受け取る。
     */
    private suspend fun uploadInternal(
        ctx: Context,
        bare: String,
        targets: List<String>? = null,
        wifiOnly: Boolean? = null
    ) {
        val f = Bgm.file(ctx, "local:$bare")
        if (!f.exists()) return
        val uid = Repo.uid() ?: return
        synchronized(uploading) { if (!uploading.add(bare)) return }
        try {
            if (wifiOnly == true) waitWifi(ctx, bare, "アップロード")
            val bytes = f.readBytes()
            val key = fileKey(KIND_BGM, bare)
            val fileDoc = fs().collection("users").document(uid).collection("p2pFiles").document(key)
            val chunksCol = fileDoc.collection("chunks")
            if (targets != null || wifiOnly != null) {
                // 宛先指定は本体より先に登録簿へ反映し、対象外端末が旧データを拾わないようにする
                val pre = mutableMapOf<String, Any>(
                    "kind" to KIND_BGM,
                    "name" to bare,
                    "from" to Prefs.deviceId(ctx),
                    "fromName" to Prefs.deviceName(ctx),
                    "at" to System.currentTimeMillis()
                )
                if (targets != null) pre["targets"] = targets
                if (wifiOnly != null) pre["wifiOnly"] = wifiOnly
                fileDoc.set(pre, SetOptions.merge()).await()
            }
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
            val reg = mutableMapOf<String, Any>(
                "chunks" to total,
                "chunkSize" to CHUNK_SIZE,
                "uploadId" to uploadId,
                "type" to "",
                "size" to bytes.size.toLong(),
                "uploadedAt" to System.currentTimeMillis()
            )
            if (targets != null) reg["targets"] = targets
            if (wifiOnly != null) reg["wifiOnly"] = wifiOnly
            fileDoc.set(reg, SetOptions.merge()).await()
            status("「" + bare + "」をアップロードしました")
        } catch (e: Exception) {
            status("「" + bare + "」のアップロードに失敗しました")
        } finally {
            synchronized(uploading) { uploading.remove(bare) }
        }
    }

    /** 端末内ファイルをクラウドから復元する（既にあれば何もしない）。 */
    /** ストレージ画面からの手動再アップロード（宛先端末とWi-Fi条件を指定）。 */
    fun reupload(ctx: Context, bare: String, targets: List<String>, wifiOnly: Boolean) {
        scope.launch { uploadInternal(ctx, bare, targets, wifiOnly) }
    }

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
            val targets = (meta.get("targets") as? List<*>)?.mapNotNull { it as? String }.orEmpty()
            if (targets.isNotEmpty() && !targets.contains(Prefs.deviceId(ctx))) {
                status("「" + bare + "」はこの端末宛てではないため受信しません")
                return false
            }
            val chunks = meta.getLong("chunks")?.toInt()
            if (chunks == null) {
                status("「" + bare + "」はまだアップロードされていません（終わると自動で受信します）")
                LogStore.add("転送", "「" + bare + "」はアップロード待ちです（終わると自動で受信します）")
                watchRegistry(ctx, bare)
                return false
            }
            if (meta.getBoolean("wifiOnly") == true) waitWifi(ctx, bare, "受信")
            val uploadId = meta.getString("uploadId") ?: ""
            status("「" + bare + "」をダウンロード中… 0%")
            val chunksCol = fileDoc.collection("chunks")
            val out = ByteArrayOutputStream()
            for (i in 0 until chunks) {
                val cd = chunksCol.document(i.toString()).get().await()
                val d = cd.getString("d") ?: throw IllegalStateException("chunk")
                if (cd.getString("u") != uploadId) throw IllegalStateException("chunk")
                out.write(Base64.decode(d, Base64.NO_WRAP))
                status("「" + bare + "」をダウンロード中… " + ((i + 1) * 100 / chunks) + "%")
            }
            val target = Bgm.file(ctx, "local:$bare")
            val tmp = File(Bgm.dir(ctx), target.name + ".dl.tmp")
            tmp.writeBytes(out.toByteArray())
            if (target.exists()) target.delete()
            val ok = tmp.renameTo(target) && target.length() > 0
            if (ok) {
                Prefs.addLocalFile(ctx, bare)
                unwatch(bare)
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

    /** 登録簿に分割データがそろうのを監視し、そろったら自動で受信する。 */
    private fun watchRegistry(ctx: Context, bare: String) {
        val uid = Repo.uid() ?: return
        val key = fileKey(KIND_BGM, bare)
        synchronized(watchers) { if (watchers.containsKey(key)) return }
        val reg = fs().collection("users").document(uid).collection("p2pFiles").document(key)
            .addSnapshotListener { snap, _ ->
                if (snap?.getLong("chunks") != null) {
                    val targets = (snap.get("targets") as? List<*>)?.mapNotNull { it as? String }.orEmpty()
                    unwatch(bare)
                    if (targets.isEmpty() || targets.contains(Prefs.deviceId(ctx))) {
                        downloadBgm(ctx, bare)
                    } else {
                        LogStore.add("転送", "「" + bare + "」はこの端末宛てではないため受信しません")
                    }
                }
            }
        synchronized(watchers) { watchers[key] = reg }
    }

    private fun unwatch(bare: String) {
        val key = fileKey(KIND_BGM, bare)
        val reg = synchronized(watchers) { watchers.remove(key) }
        reg?.remove()
    }

    /**
     * 自分が持っている端末内ファイルで、クラウド側に分割データが無い・古いものを送り直す。
     * 起動時と、新しい端末が接続されたときに MainActivity から呼ばれる。
     */
    fun verifyOwnFiles(ctx: Context) {
        scope.launch {
            val uid = Repo.uid() ?: return@launch
            for (bare in Prefs.localFiles(ctx)) {
                try {
                    val f = Bgm.file(ctx, "local:$bare")
                    if (!f.exists()) continue
                    val meta = fs().collection("users").document(uid).collection("p2pFiles")
                        .document(fileKey(KIND_BGM, bare)).get().await()
                    val chunks = meta.getLong("chunks")
                    val size = meta.getLong("size")
                    if (chunks == null || (size != null && size != f.length())) {
                        val targets = (meta.get("targets") as? List<*>)?.mapNotNull { it as? String }
                        uploadInternal(ctx, bare, targets, meta.getBoolean("wifiOnly"))
                    }
                } catch (e: Exception) { }
            }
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

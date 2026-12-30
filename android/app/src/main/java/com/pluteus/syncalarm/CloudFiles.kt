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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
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
    // 転送は混雑を避けるため、アップロード／ダウンロードとも同時に一端末ずつ。
    // この端末内は Mutex、全端末間は Firestore ロックで直列化する。
    private val uploadMutex = Mutex()
    private val downloadMutex = Mutex()
    private val targetedAttempted = mutableSetOf<String>() // 宛先受信を試した uploadId
    private var targetedWatchReg: ListenerRegistration? = null
    private val watchers = mutableMapOf<String, ListenerRegistration>() // 登録簿の監視中

    /** 進捗・結果の表示用（MainActivity が設定画面の表示に結びつける）。 */
    var onStatus: ((String) -> Unit)? = null

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        LogStore.init(ctx)
    }

    private fun status(text: String) {
        mainHandler.post { onStatus?.invoke(text) }
        // ログにも残す（進捗％は同じ行を書き換えて最新化、完了・失敗・開始は新しい行）
        if (text.contains("中…") && Regex("""\d+%$""").containsMatchIn(text)) LogStore.progress(text)
        else LogStore.add("転送", text)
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
     * 全端末共通の転送ロック（state/transferUp・state/transferDown）。
     * 45秒期限＋15秒ごとに更新するので、保持端末が落ちても期限切れで解放される。
     * 戻り値は解放用の suspend ラムダ。
     */
    private suspend fun acquireTransferLock(ctx: Context, dir: String, bare: String): suspend () -> Unit {
        val uid = Repo.uid() ?: return {}
        val ref = fs().collection("users").document(uid).collection("state")
            .document(if (dir == "up") "transferUp" else "transferDown")
        val myId = Prefs.deviceId(ctx)
        var waited = false
        while (true) {
            val got = try {
                fs().runTransaction { tx ->
                    val snap = tx.get(ref)
                    val holder = snap.getString("holder")
                    val exp = snap.getLong("expiresAtMs") ?: 0L
                    val now = TimeSync.now(ctx)
                    if (holder.isNullOrEmpty() || holder == myId || exp < now) {
                        tx.set(
                            ref,
                            mapOf(
                                "holder" to myId,
                                "holderName" to Prefs.deviceName(ctx),
                                "file" to bare,
                                "expiresAtMs" to now + 45000L
                            ),
                            SetOptions.merge()
                        )
                        true
                    } else false
                }.await()
            } catch (e: Exception) { false }
            if (got) break
            if (!waited) {
                waited = true
                status("「" + bare + "」は他の端末の" + (if (dir == "up") "アップロード" else "ダウンロード") + "待ちです（終わったら自動で開始します）")
            }
            delay(3000)
        }
        val active = AtomicBoolean(true)
        scope.launch {
            while (active.get()) {
                delay(15000)
                if (!active.get()) break
                try {
                    fs().runTransaction { tx ->
                        val snap = tx.get(ref)
                        if (snap.getString("holder") == myId) {
                            tx.set(ref, mapOf("expiresAtMs" to TimeSync.now(ctx) + 45000L), SetOptions.merge())
                        }
                        true
                    }.await()
                } catch (e: Exception) { }
            }
        }
        return {
            active.set(false)
            try {
                fs().runTransaction { tx ->
                    val snap = tx.get(ref)
                    if (snap.getString("holder") == myId) {
                        tx.set(
                            ref,
                            mapOf<String, Any?>("holder" to null, "expiresAtMs" to 0L),
                            SetOptions.merge()
                        )
                    }
                    true
                }.await()
            } catch (e: Exception) { }
        }
    }

    /**
     * この端末宛てに再アップロードされたファイルの監視。
     * オンラインになった時点（起動時・再接続時のスナップショット）で自動受信を開始する。
     * オフライン中に宛先指定された分もここで拾う。
     */
    fun startTargetedWatch(ctx: Context) {
        init(ctx)
        val uid = Repo.uid() ?: return
        synchronized(watchers) { if (targetedWatchReg != null) return }
        val reg = fs().collection("users").document(uid).collection("p2pFiles")
            .addSnapshotListener { snap, _ ->
                if (snap == null) return@addSnapshotListener
                val metas = snap.documents.mapNotNull { it.data }
                scope.launch { checkTargeted(ctx, metas) }
            }
        synchronized(watchers) { targetedWatchReg = reg }
    }

    private suspend fun checkTargeted(ctx: Context, metas: List<Map<String, Any>>) {
        val myId = Prefs.deviceId(ctx)
        for (meta in metas) {
            if (meta["kind"] != KIND_BGM) continue // Android版が受け取るのは曲のみ
            val name = meta["name"] as? String ?: continue
            if ((meta["chunks"] as? Number) == null) continue
            val targets = (meta["targets"] as? List<*>)?.mapNotNull { it as? String }.orEmpty()
            if (!targets.contains(myId)) continue
            if (meta["from"] == myId) continue
            val attemptKey = name + "@" + (meta["uploadId"] as? String ?: "")
            val fresh = synchronized(targetedAttempted) { targetedAttempted.add(attemptKey) }
            if (!fresh) continue
            val f = Bgm.file(ctx, "local:$name")
            val size = (meta["size"] as? Number)?.toLong()
            if (f.exists() && size != null && f.length() == size) continue // 受信済み
            status("「" + name + "」はこの端末宛てのため受信を開始します")
            downloadInternal(ctx, name)
        }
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
        if (wifiOnly == true) waitWifi(ctx, bare, "アップロード")
        // アップロードは同時に一端末ずつ（この端末の Mutex＋全端末ロックは内側で取る）
        uploadMutex.withLock { uploadInternalLocked(ctx, bare, targets, wifiOnly) }
    }

    private suspend fun uploadInternalLocked(
        ctx: Context,
        bare: String,
        targets: List<String>? = null,
        wifiOnly: Boolean? = null
    ) {
        val f = Bgm.file(ctx, "local:$bare")
        if (!f.exists()) return
        val uid = Repo.uid() ?: return
        synchronized(uploading) { if (!uploading.add(bare)) return }
        var releaseLock: (suspend () -> Unit)? = null
        try {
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
            releaseLock = acquireTransferLock(ctx, "up", bare)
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
            try { releaseLock?.invoke() } catch (e: Exception) { }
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

    private suspend fun downloadInternal(ctx: Context, bare: String): Boolean =
        // ダウンロードは同時に一端末ずつ（この端末の Mutex＋全端末ロックは内側で取る）
        downloadMutex.withLock { downloadInternalLocked(ctx, bare) }

    private suspend fun downloadInternalLocked(ctx: Context, bare: String): Boolean {
        val uid = Repo.uid() ?: return false
        var releaseLock: (suspend () -> Unit)? = null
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
            releaseLock = acquireTransferLock(ctx, "down", bare)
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
        } finally {
            try { releaseLock?.invoke() } catch (e: Exception) { }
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

package com.pluteus.syncalarm

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * 端末内ファイルのP2P同期（鳴動曲）。PWA版（v16〜）と相互運用する。
 * - 仕組みはPWA版と同じ：提供側が users/{uid}/p2pFiles/{fileKey} に提供情報を置き、
 *   欲しい端末が requests/{deviceId} にリクエストを書く。提供側が WebRTC DataChannel で直接送る。
 * - 接続の合図は users/{uid}/p2pCalls/{pairKey}（offer/answer）と ice サブコレクション（候補は cand の中に入れる）。
 * - プロトコル：先頭にJSON文字列 {kind,name,size,type}、続いてバイナリ（16KBずつ）、最後にJSON {"done":true}。
 * - Android版が扱うのは鳴動曲（kind="bgm"）のみ。VRMはPWA側同士で完結する。
 */
object P2p {
    private const val KIND_BGM = "bgm"
    private const val CHUNK = 16 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var factory: PeerConnectionFactory? = null
    private var appCtx: Context? = null
    private var started = false

    private var filesReg: ListenerRegistration? = null
    private var callsReg: ListenerRegistration? = null
    private val reqRegs = mutableMapOf<String, ListenerRegistration>()
    private val myOffers = mutableMapOf<String, Map<String, Any?>>()
    private val sendingTo = mutableSetOf<String>()
    private val sentAt = mutableMapOf<String, Long>()
    private val recvSessions = mutableMapOf<String, String>()
    private val requestedAt = mutableMapOf<String, Long>()

    /** 進捗・結果の表示用（MainActivity が設定画面の表示に結びつける）。 */
    var onStatus: ((String) -> Unit)? = null

    /** 曲を受信して保存できたときに呼ばれる（引数は裸ファイル名）。 */
    var onTrackReceived: ((String) -> Unit)? = null

    private fun fs(): FirebaseFirestore = FirebaseFirestore.getInstance()

    private fun fileKey(kind: String, bare: String): String = kind + "_" + bare.replace("/", "_")

    private fun status(text: String) {
        mainHandler.post { onStatus?.invoke(text) }
        // ログにも残す（進捗％は0%のときだけ）
        if (!text.contains("中…") || text.contains("0%")) LogStore.add("転送", text)
    }

    fun start(ctx: Context) {
        if (started) return
        if (Repo.uid() == null) return
        started = true
        appCtx = ctx.applicationContext
        LogStore.init(ctx)
        ensureFactory()
        watchFiles()
        watchCalls()
    }

    private fun ensureFactory() {
        if (factory != null) return
        val ctx = appCtx ?: return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(ctx).createInitializationOptions()
        )
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    private fun rtcConfig(): PeerConnection.RTCConfiguration =
        PeerConnection.RTCConfiguration(
            listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        )

    // ---------- 受信リクエスト ----------

    /** 選択中の端末内ファイルがこの端末に無いとき、提供側へ受信リクエストを書く。 */
    fun requestFile(ctx: Context, selectionName: String) {
        val u = Repo.uid() ?: return
        if (!Bgm.isLocal(selectionName)) return
        val key = fileKey(KIND_BGM, Bgm.bare(selectionName))
        val now = System.currentTimeMillis()
        val last = requestedAt[key]
        if (last != null && now - last < 30000) return
        requestedAt[key] = now
        fs().collection("users").document(u).collection("p2pFiles").document(key)
            .collection("requests").document(Prefs.deviceId(ctx))
            .set(mapOf("at" to now, "name" to Prefs.deviceName(ctx)))
    }

    // ---------- 端末内ファイルの登録（提供側になる） ----------

    /** ファイルピッカーで選ばれたURIを端末内にコピーし、提供情報を書く。成功したら裸ファイル名を返す。 */
    suspend fun registerLocalFile(ctx: Context, uri: Uri): String? {
        val u = Repo.uid() ?: return null
        val bare = queryDisplayName(ctx, uri) ?: return null
        val target = Bgm.file(ctx, "local:$bare")
        val tmp = File(Bgm.dir(ctx), target.name + ".p2p.tmp")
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
        return bare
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

    // ---------- 監視（送信側・受信側） ----------

    private fun watchFiles() {
        val u = Repo.uid() ?: return
        val ctx = appCtx ?: return
        val myId = Prefs.deviceId(ctx)
        filesReg?.remove()
        filesReg = fs().collection("users").document(u).collection("p2pFiles")
            .addSnapshotListener { snap, _ ->
                if (snap == null) return@addSnapshotListener
                val mine = mutableMapOf<String, Map<String, Any?>>()
                for (d in snap.documents) {
                    val data = d.data ?: continue
                    if (data["from"] == myId && data["name"] != null) mine[d.id] = data
                }
                myOffers.clear(); myOffers.putAll(mine)
                for (key in mine.keys) {
                    if (reqRegs.containsKey(key)) continue
                    reqRegs[key] = fs().collection("users").document(u).collection("p2pFiles")
                        .document(key).collection("requests")
                        .addSnapshotListener { rq, _ ->
                            if (rq == null) return@addSnapshotListener
                            for (rd in rq.documents) {
                                if (rd.id != myId) maybeSend(key, rd.id)
                            }
                        }
                }
                for (key in reqRegs.keys.toList()) {
                    if (!mine.containsKey(key)) reqRegs.remove(key)?.remove()
                }
            }
    }

    private fun watchCalls() {
        val u = Repo.uid() ?: return
        val ctx = appCtx ?: return
        val myId = Prefs.deviceId(ctx)
        callsReg?.remove()
        callsReg = fs().collection("users").document(u).collection("p2pCalls")
            .addSnapshotListener { snap, _ ->
                if (snap == null) return@addSnapshotListener
                for (d in snap.documents) {
                    val data = d.data ?: continue
                    if (data["to"] == myId && data["offer"] != null && data["session"] != null) {
                        maybeReceive(d.id, data)
                    }
                }
            }
    }

    // ---------- WebRTC 共通部品 ----------

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(s: String?) {}
        override fun onSetFailure(s: String?) {}
    }

    private class PcObserver(
        private val onIce: (IceCandidate) -> Unit = {},
        private val onChannel: (DataChannel) -> Unit = {},
        private val onIceState: (PeerConnection.IceConnectionState) -> Unit = {}
    ) : PeerConnection.Observer {
        override fun onIceCandidate(c: IceCandidate?) { if (c != null) onIce(c) }
        override fun onDataChannel(dc: DataChannel?) { if (dc != null) onChannel(dc) }
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) { if (s != null) onIceState(s) }
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
        override fun onIceCandidatesRemoved(a: Array<out IceCandidate>?) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(r: RtpReceiver?, streams: Array<out MediaStream>?) {}
    }

    /**
     * ICE候補の取りこぼし防止（PWA版v13と同じ方式）：
     * リモート説明が入る前に届いた候補はキューに貯め、入った時点でまとめて流す。
     * 候補は cand の中に入れる形（PWAの RTCIceCandidate.toJSON() と同じ形）で読み書きする。
     */
    private class IceQueue(
        private val pc: PeerConnection,
        iceCol: CollectionReference,
        private val session: String,
        private val myId: String
    ) {
        private var remoteSet = false
        private val pending = mutableListOf<IceCandidate>()
        val reg: ListenerRegistration = iceCol.addSnapshotListener { snap, _ ->
            if (snap == null) return@addSnapshotListener
            for (ch in snap.documentChanges) {
                if (ch.type != DocumentChange.Type.ADDED) continue
                val d = ch.document.data ?: continue
                if (d["by"] == myId || d["session"] != session) continue
                val candMap = d["cand"] as? Map<*, *> ?: continue
                val candStr = candMap["candidate"] as? String ?: continue
                val cand = IceCandidate(
                    candMap["sdpMid"] as? String,
                    (candMap["sdpMLineIndex"] as? Number)?.toInt() ?: 0,
                    candStr
                )
                synchronized(pending) {
                    if (remoteSet) pc.addIceCandidate(cand) else pending.add(cand)
                }
            }
        }

        fun markRemoteSet() {
            synchronized(pending) {
                remoteSet = true
                for (c in pending) pc.addIceCandidate(c)
                pending.clear()
            }
        }
    }

    private fun iceWriter(iceCol: CollectionReference, session: String, myId: String): (IceCandidate) -> Unit =
        { c ->
            iceCol.add(
                mapOf(
                    "by" to myId,
                    "session" to session,
                    "cand" to mapOf(
                        "candidate" to c.sdp,
                        "sdpMid" to c.sdpMid,
                        "sdpMLineIndex" to c.sdpMLineIndex
                    )
                )
            )
        }

    // ---------- 送信 ----------

    private fun maybeSend(fileKey: String, requesterId: String) {
        val offer = myOffers[fileKey] ?: return
        if (offer["kind"] != KIND_BGM) return
        if (sendingTo.contains(requesterId)) return
        val sentKey = "$fileKey@$requesterId"
        val last = sentAt[sentKey]
        if (last != null && System.currentTimeMillis() - last < 60000) return
        sendingTo.add(requesterId)
        scope.launch {
            var ok = false
            try { ok = sendFile(offer, requesterId) } catch (e: Exception) { }
            sendingTo.remove(requesterId)
            if (ok) {
                sentAt[sentKey] = System.currentTimeMillis()
            } else {
                // 失敗したらリクエストを取り下げ、相手の再リクエストを待つ
                val u = Repo.uid()
                if (u != null) {
                    try {
                        fs().collection("users").document(u).collection("p2pFiles").document(fileKey)
                            .collection("requests").document(requesterId).delete()
                    } catch (e: Exception) { }
                }
            }
        }
    }

    private suspend fun sendFile(offer: Map<String, Any?>, requesterId: String): Boolean {
        val ctx = appCtx ?: return false
        val u = Repo.uid() ?: return false
        val myId = Prefs.deviceId(ctx)
        val bare = offer["name"] as? String ?: return false
        val f = Bgm.file(ctx, "local:$bare")
        if (!f.exists() || f.length() <= 0) return false
        val bytes = kotlinx.coroutines.withContext(Dispatchers.IO) { f.readBytes() }
        ensureFactory()
        val fac = factory ?: return false
        val session = System.currentTimeMillis().toString() + "_" + (Math.random() * 1e6).toInt()
        val pairKey = listOf(myId, requesterId).sorted().joinToString("__")
        val callDoc = fs().collection("users").document(u).collection("p2pCalls").document(pairKey)
        val iceCol = callDoc.collection("ice")

        var finished = false
        var ansReg: ListenerRegistration? = null
        var ice: IceQueue? = null
        var pcRef: PeerConnection? = null
        fun cleanup() {
            ansReg?.remove(); ansReg = null
            ice?.reg?.remove()
            try { pcRef?.close() } catch (e: Exception) { }
            try { pcRef?.dispose() } catch (e: Exception) { }
        }
        mainHandler.postDelayed({
            if (!finished) { finished = true; status("「$bare」の送信がタイムアウトしました"); cleanup() }
        }, 120000)

        val result = kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { cont ->
            val pc = fac.createPeerConnection(rtcConfig(), PcObserver(
                onIce = iceWriter(iceCol, session, myId),
                onIceState = { st ->
                    if (st == PeerConnection.IceConnectionState.FAILED && !finished) {
                        finished = true; cleanup(); if (cont.isActive) cont.resume(false) {}
                    }
                }
            ))
            if (pc == null) { if (cont.isActive) cont.resume(false) {}; return@suspendCancellableCoroutine }
            pcRef = pc
            ice = IceQueue(pc, iceCol, session, myId)
            val dc = pc.createDataChannel("file", DataChannel.Init())
            dc.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(l: Long) {}
                override fun onStateChange() {
                    if (dc.state() == DataChannel.State.OPEN) {
                        scope.launch(Dispatchers.IO) {
                            var okSend = true
                            try {
                                status("「$bare」を送信中… 0%")
                                val header = JSONObject()
                                    .put("kind", KIND_BGM).put("name", bare)
                                    .put("size", bytes.size).put("type", "audio/mpeg")
                                    .toString()
                                dc.send(DataChannel.Buffer(ByteBuffer.wrap(header.toByteArray(Charsets.UTF_8)), false))
                                var off = 0
                                while (off < bytes.size) {
                                    while (dc.bufferedAmount() > 1024 * 1024) Thread.sleep(60)
                                    val len = minOf(CHUNK, bytes.size - off)
                                    if (!dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes, off, len), true))) {
                                        Thread.sleep(30); continue
                                    }
                                    off += len
                                    if (off % (CHUNK * 32) < CHUNK) {
                                        status("「$bare」を送信中… " + (off * 100 / bytes.size) + "%")
                                    }
                                }
                                val doneMsg = JSONObject().put("done", true).toString()
                                dc.send(DataChannel.Buffer(ByteBuffer.wrap(doneMsg.toByteArray(Charsets.UTF_8)), false))
                                Thread.sleep(600)
                            } catch (e: Exception) { okSend = false }
                            if (!finished) {
                                finished = true
                                status(if (okSend) "「$bare」を送信しました" else "「$bare」の送信に失敗しました")
                                cleanup()
                                if (cont.isActive) cont.resume(okSend) {}
                            }
                        }
                    }
                }
                override fun onMessage(buffer: DataChannel.Buffer?) {}
            })
            pc.createOffer(object : SimpleSdpObserver() {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (desc == null) { if (!finished) { finished = true; cleanup(); if (cont.isActive) cont.resume(false) {} }; return }
                    pc.setLocalDescription(object : SimpleSdpObserver() {
                        override fun onSetSuccess() {
                            callDoc.set(
                                mapOf(
                                    "offer" to mapOf("type" to "offer", "sdp" to desc.description),
                                    "answer" to null,
                                    "session" to session,
                                    "from" to myId,
                                    "to" to requesterId,
                                    "kind" to KIND_BGM,
                                    "name" to bare
                                )
                            )
                            ansReg = callDoc.addSnapshotListener { snap, _ ->
                                val d = snap?.data ?: return@addSnapshotListener
                                if (d["session"] != session) return@addSnapshotListener
                                val ans = d["answer"] as? Map<*, *> ?: return@addSnapshotListener
                                val sdp = ans["sdp"] as? String ?: return@addSnapshotListener
                                if (pc.remoteDescription != null) return@addSnapshotListener
                                pc.setRemoteDescription(object : SimpleSdpObserver() {
                                    override fun onSetSuccess() { ice?.markRemoteSet() }
                                }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
                            }
                        }
                        override fun onSetFailure(s: String?) {
                            if (!finished) { finished = true; cleanup(); if (cont.isActive) cont.resume(false) {} }
                        }
                    }, desc)
                }
                override fun onCreateFailure(s: String?) {
                    if (!finished) { finished = true; cleanup(); if (cont.isActive) cont.resume(false) {} }
                }
            }, MediaConstraints())
            cont.invokeOnCancellation { cleanup() }
        }
        return result
    }

    // ---------- 受信 ----------

    private fun maybeReceive(pairKey: String, data: Map<String, Any?>) {
        val session = data["session"] as? String ?: return
        if (recvSessions[pairKey] == session) return
        if (data["kind"] != KIND_BGM) return // Android版が受け取るのは曲だけ
        recvSessions[pairKey] = session
        val offerMap = data["offer"] as? Map<*, *> ?: return
        val sdp = offerMap["sdp"] as? String ?: return
        val ctx = appCtx ?: return
        val u = Repo.uid() ?: return
        val myId = Prefs.deviceId(ctx)
        ensureFactory()
        val fac = factory ?: return
        val callDoc = fs().collection("users").document(u).collection("p2pCalls").document(pairKey)
        val iceCol = callDoc.collection("ice")
        var pcRef: PeerConnection? = null
        val pc = fac.createPeerConnection(rtcConfig(), PcObserver(
            onIce = iceWriter(iceCol, session, myId),
            onChannel = { dc -> attachReceiver(dc, pcRef) }
        )) ?: return
        pcRef = pc
        val ice = IceQueue(pc, iceCol, session, myId)
        pc.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                ice.markRemoteSet()
                pc.createAnswer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(desc: SessionDescription?) {
                        if (desc == null) return
                        pc.setLocalDescription(object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                callDoc.set(
                                    mapOf("answer" to mapOf("type" to "answer", "sdp" to desc.description)),
                                    SetOptions.merge()
                                )
                            }
                        }, desc)
                    }
                }, MediaConstraints())
            }
            override fun onSetFailure(s: String?) { ice.reg.remove() }
        }, SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    private fun attachReceiver(dc: DataChannel, pc: PeerConnection?) {
        val ctx = appCtx ?: return
        val u = Repo.uid() ?: return
        var metaName: String? = null
        var metaSize = 0L
        var received = 0L
        val out = ByteArrayOutputStream()
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(l: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null) return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                if (!buffer.binary) {
                    val msg = try { JSONObject(String(bytes, Charsets.UTF_8)) } catch (e: Exception) { null } ?: return
                    if (msg.has("size")) {
                        metaName = msg.optString("name")
                        metaSize = msg.optLong("size")
                        status("「$metaName」を受信中… 0%")
                    } else if (msg.optBoolean("done") && metaName != null) {
                        val name = metaName ?: return
                        scope.launch(Dispatchers.IO) {
                            val target = Bgm.file(ctx, "local:$name")
                            val tmp = File(Bgm.dir(ctx), target.name + ".p2p.tmp")
                            val okSave = try {
                                tmp.outputStream().use { it.write(out.toByteArray()) }
                                if (target.exists()) target.delete()
                                tmp.renameTo(target)
                                target.exists() && target.length() > 0
                            } catch (e: Exception) {
                                try { tmp.delete() } catch (e2: Exception) { }
                                false
                            }
                            if (okSave) {
                                Prefs.addLocalFile(ctx, name)
                                try {
                                    fs().collection("users").document(u).collection("p2pFiles")
                                        .document(fileKey(KIND_BGM, name)).collection("requests")
                                        .document(Prefs.deviceId(ctx)).delete()
                                } catch (e: Exception) { }
                                status("「$name」を受信しました")
                                mainHandler.post { onTrackReceived?.invoke(name) }
                            } else {
                                status("受信したファイルの保存に失敗しました")
                            }
                            try { pc?.close() } catch (e: Exception) { }
                            try { pc?.dispose() } catch (e: Exception) { }
                        }
                    }
                } else {
                    out.write(bytes)
                    received += bytes.size
                    if (metaSize > 0 && received % (CHUNK * 32) < CHUNK) {
                        status("「$metaName」を受信中… " + (received * 100 / metaSize) + "%")
                    }
                }
            }
        })
    }
}

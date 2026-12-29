package com.pluteus.syncalarm

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions

/**
 * 共有メモの本文と同期（PWA v17 と同じ仕様・同じ保存先 users/{uid}/state/memo）。
 * - 本文は全端末で共有し、どの端末で入力しても即時反映する
 * - 書き込みは350msデバウンス。自分の書き込みのエコーは updatedBy で無視する
 * - 自分が編集中（未送信の変更あり）の間はリモートを取り込まず、自分の内容を優先する
 * メモ画面・キーボード画面の開閉は端末ごとで、ここでは扱わない。
 */
object MemoStore {
    var text: String = ""
        private set
    var caret: Int = 0
    /** 選択範囲（全端末で同期）。 */
    var selStart: Int = 0
    var selEnd: Int = 0
    /** 同期クリップボードの文字列と、最後に書いた端末。 */
    var clip: String = ""
    var clipBy: String = ""
    var fontSp: Float = 18f
    /** ズーム倍率（全端末共通）。fontSp は 18f × zoom で決まる。 */
    var zoom: Float = 1f
        private set
    /** メモ画面の回転角（0/90/180/270、全端末共通）。 */
    var rot: Int = 0
        private set

    // 共有メモ／共有キーボードの排他利用（それぞれ1台まで、後から開いた端末が優先）
    var memoHolder: String = ""
        private set
    var memoHolderAt: Long = 0
        private set
    var kbdHolder: String = ""
        private set
    var kbdHolderAt: Long = 0
        private set

    private var dirty = false
    private var lastSent: String = ""
    private var reg: ListenerRegistration? = null
    private var started = false
    private var deviceId: String = ""
    private val handler = Handler(Looper.getMainLooper())
    private var pendingWrite: Runnable? = null
    private var lastSentCaret: Int = 0
    private var lastSentSel: String = "0:0"
    private var pendingCaret: Runnable? = null
    private var lastLocalCaretAt: Long = 0 // この端末で最後にキャレットを動かした時刻（競合回避用）

    /** リモート本文を取り込んだときに呼ぶ（表示中アクティビティが設定する）。 */
    var onRemoteUpdate: (() -> Unit)? = null
    /** 同期状態の表示更新用。 */
    var onSyncState: ((String) -> Unit)? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("memo_store", Context.MODE_PRIVATE)

    fun start(ctx: Context) {
        if (started) return
        val uid = Repo.uid() ?: return
        val doc = Repo.memoDoc(uid) ?: return
        started = true
        deviceId = Prefs.deviceId(ctx)
        val p = prefs(ctx)
        text = p.getString("text", "") ?: ""
        lastSent = text
        caret = text.length
        lastSentCaret = caret
        zoom = p.getFloat("zoom", p.getFloat("fontSp", 18f) / 18f).coerceIn(0.6f, 4f)
        fontSp = 18f * zoom
        rot = ((p.getInt("rot", 0) % 360) + 360) % 360
        resetHistory()
        reg = doc.addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) return@addSnapshotListener
            val remoteCaret = snap.getLong("caret")?.toInt()
            val remoteSelStart = snap.getLong("selStart")?.toInt() ?: remoteCaret
            val remoteSelEnd = snap.getLong("selEnd")?.toInt() ?: remoteCaret
            val by = snap.getString("updatedBy")
            if (by != null && by == deviceId) { // 自分のエコー
                if (remoteCaret != null) lastSentCaret = remoteCaret
                if (remoteSelStart != null && remoteSelEnd != null) {
                    lastSentSel = remoteSelStart.toString() + ":" + remoteSelEnd
                }
                return@addSnapshotListener
            }
            // 同期クリップボードの受信
            val rc = snap.getString("clip")
            if (rc != null && rc != clip) {
                clip = rc
                clipBy = snap.getString("clipBy") ?: ""
            }
            val rz = snap.getDouble("zoom")?.toFloat()
            if (rz != null) {
                val nz = rz.coerceIn(0.6f, 4f)
                if (nz != zoom) {
                    zoom = nz
                    fontSp = 18f * nz
                    persist(ctx)
                    onRemoteUpdate?.invoke()
                }
            }
            val rr = snap.getLong("rot")?.toInt()
            if (rr != null) {
                val nr = ((rr % 360) + 360) % 360
                if (nr != rot) {
                    rot = nr
                    persist(ctx)
                    onRemoteUpdate?.invoke()
                }
            }
            val mh = snap.getString("memoHolder") ?: ""
            val mha = snap.getLong("memoHolderAt") ?: 0L
            val kh = snap.getString("kbdHolder") ?: ""
            val kha = snap.getLong("kbdHolderAt") ?: 0L
            if (mh != memoHolder || mha != memoHolderAt || kh != kbdHolder || kha != kbdHolderAt) {
                memoHolder = mh; memoHolderAt = mha; kbdHolder = kh; kbdHolderAt = kha
                onRemoteUpdate?.invoke()
            }
            val t = snap.getString("text")
            if (t != null && t != lastSent) {
                if (dirty) return@addSnapshotListener // 編集中はローカル優先
                val prevCaret = caret
                text = t
                lastSent = t
                if (remoteCaret != null) {
                    caret = remoteCaret.coerceIn(0, text.length)
                    lastSentCaret = caret
                    if (caret != prevCaret) LogStore.add("メモ", "キャレットを受信しました（位置 " + caret + "）")
                } else if (caret > text.length) {
                    caret = text.length
                }
                resetHistory() // 他端末の編集が来たら、この端末の履歴はそこを起点にし直す
                persist(ctx)
                onRemoteUpdate?.invoke()
            } else if (remoteCaret != null &&
                System.currentTimeMillis() - lastLocalCaretAt > 1500 &&
                (remoteCaret != caret || remoteSelStart != selStart || remoteSelEnd != selEnd)
            ) {
                // キャレット・選択範囲だけの同期（タップした行・位置・選択が他の端末にも伝わる）。
                // この端末で直前にキャレットを動かしている間だけ競合回避で取り込まない
                caret = remoteCaret.coerceIn(0, text.length)
                selStart = (remoteSelStart ?: caret).coerceIn(0, text.length)
                selEnd = (remoteSelEnd ?: caret).coerceIn(selStart, text.length)
                lastSentCaret = caret
                lastSentSel = selStart.toString() + ":" + selEnd
                LogStore.add("メモ", "キャレットを受信しました（位置 " + caret + "）")
                onRemoteUpdate?.invoke()
            }
        }
    }

    private fun persist(ctx: Context) {
        prefs(ctx).edit().putString("text", text).putFloat("fontSp", fontSp).putFloat("zoom", zoom).putInt("rot", rot).apply()
    }

    fun setLocal(ctx: Context, newText: String, newCaret: Int) {
        // 行の挿入・削除があったら $参照の行番号を自動修正する（数式メモ帳と同じ）
        // 連続した行参照・数値＋行参照には表示テキスト自体に + を補う（$1$2 → $1 + $2）
        val fixed = MemoCalc.fixImplicitPlus(MemoCalc.fixRefs(text, newText), newCaret)
        text = fixed.first
        caret = fixed.second.coerceIn(0, text.length)
        selStart = caret; selEnd = caret // 編集したら選択は解除
        lastLocalCaretAt = System.currentTimeMillis()
        persist(ctx)
        dirty = true
        onSyncState?.invoke("同期待ち…")
        pendingWrite?.let { handler.removeCallbacks(it) }
        val r = Runnable { flush(ctx) }
        pendingWrite = r
        handler.postDelayed(r, 350)
        if (!applyingHist) scheduleHist()
    }

    /* アンドゥ／リドゥ（編集が500ms止まったら1履歴として確定。履歴はこの端末のみ） */
    data class HistState(val text: String, val caret: Int)

    private val undoStack = mutableListOf<HistState>()
    private val redoStack = mutableListOf<HistState>()
    private var applyingHist = false
    private var histRunnable: Runnable? = null
    var onHistoryChanged: (() -> Unit)? = null

    fun canUndo(): Boolean = undoStack.size > 1
    fun canRedo(): Boolean = redoStack.isNotEmpty()

    private fun resetHistory() {
        undoStack.clear()
        undoStack.add(HistState(text, caret))
        redoStack.clear()
        onHistoryChanged?.invoke()
    }

    private fun scheduleHist() {
        histRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            val top = undoStack.lastOrNull()
            if (top == null || top.text != text) {
                undoStack.add(HistState(text, caret))
                while (undoStack.size > 200) undoStack.removeAt(0)
                redoStack.clear()
            }
            onHistoryChanged?.invoke()
        }
        histRunnable = r
        handler.postDelayed(r, 500)
    }

    fun undo(ctx: Context) {
        if (undoStack.size <= 1) return
        redoStack.add(undoStack.removeAt(undoStack.size - 1))
        val prev = undoStack.last()
        applyingHist = true
        setLocal(ctx, prev.text, prev.caret)
        applyingHist = false
        onHistoryChanged?.invoke()
    }

    fun redo(ctx: Context) {
        if (redoStack.isEmpty()) return
        val nxt = redoStack.removeAt(redoStack.size - 1)
        undoStack.add(nxt)
        applyingHist = true
        setLocal(ctx, nxt.text, nxt.caret)
        applyingHist = false
        onHistoryChanged?.invoke()
    }

    /** 表示形式（小数／切捨／繰上／四捨五入。この端末のみ）。 */
    fun dispMode(ctx: Context): String = prefs(ctx).getString("mode", "decimal") ?: "decimal"

    fun setDispMode(ctx: Context, m: String) {
        prefs(ctx).edit().putString("mode", m).apply()
    }

    /** 画面を閉じるときなどに未送信分をすぐ送る。 */
    fun flushNow(ctx: Context) {
        pendingWrite?.let { handler.removeCallbacks(it) }
        pendingWrite = null
        flush(ctx)
    }

    private fun flush(ctx: Context) {
        if (!dirty) return
        val uid = Repo.uid() ?: return
        val doc = Repo.memoDoc(uid) ?: return
        val writing = text
        val writingCaret = caret
        val writingSel = selStart.toString() + ":" + selEnd
        doc.set(
            mapOf(
                "text" to writing,
                "caret" to writingCaret,
                "selStart" to selStart,
                "selEnd" to selEnd,
                "updatedBy" to deviceId,
                "updatedAt" to FieldValue.serverTimestamp()
            ),
            SetOptions.merge()
        ).addOnSuccessListener {
            lastSent = writing
            lastSentCaret = writingCaret
            lastSentSel = writingSel
            if (text == writing) dirty = false
            onSyncState?.invoke("同期済み")
        }.addOnFailureListener {
            onSyncState?.invoke("同期できませんでした")
        }
    }

    /** キャレット位置だけを移動して同期する（タップやカーソル移動用、250msデバウンス）。 */
    fun setCaret(ctx: Context, pos: Int) {
        setSelection(ctx, pos, pos)
    }

    /** キャレット＋選択範囲を移動して同期する（250msデバウンス）。 */
    fun setSelection(ctx: Context, start: Int, end: Int) {
        selStart = start.coerceIn(0, text.length)
        selEnd = end.coerceIn(selStart, text.length)
        caret = selEnd
        lastLocalCaretAt = System.currentTimeMillis()
        if (caret == lastSentCaret && selStart.toString() + ":" + selEnd == lastSentSel) return
        pendingCaret?.let { handler.removeCallbacks(it) }
        val r = Runnable { flushCaret(ctx) }
        pendingCaret = r
        handler.postDelayed(r, 250)
    }

    private fun flushCaret(ctx: Context) {
        val uid = Repo.uid() ?: return
        val doc = Repo.memoDoc(uid) ?: return
        val c = caret
        val ss = selStart
        val se = selEnd
        doc.set(
            mapOf(
                "caret" to c,
                "selStart" to ss,
                "selEnd" to se,
                "updatedBy" to deviceId,
                "updatedAt" to FieldValue.serverTimestamp()
            ),
            SetOptions.merge()
        ).addOnSuccessListener {
            lastSentCaret = c
            lastSentSel = ss.toString() + ":" + se
            LogStore.add("メモ", "キャレットを送信しました（位置 " + c + "）")
        }
    }

    /** 同期クリップボードへ書く（他の端末の貼り付けで使える）。 */
    fun writeClip(ctx: Context, s: String) {
        LogStore.add("メモ", "同期クリップボードへ書込: 「" + s.take(30) + "」")
        clip = s
        clipBy = deviceId
        val uid = Repo.uid() ?: return
        val doc = Repo.memoDoc(uid) ?: return
        doc.set(
            mapOf(
                "clip" to s,
                "clipBy" to deviceId,
                "updatedBy" to deviceId,
                "updatedAt" to FieldValue.serverTimestamp()
            ),
            SetOptions.merge()
        )
    }

    fun saveFont(ctx: Context) {
        prefs(ctx).edit().putFloat("fontSp", fontSp).apply()
    }

    private var pendingZoom: Runnable? = null

    /** ズーム倍率を変えて全端末へ同期する（400msデバウンス）。 */
    fun setZoom(ctx: Context, z: Float) {
        val nz = z.coerceIn(0.6f, 4f)
        if (nz == zoom) return
        zoom = nz
        fontSp = 18f * nz
        persist(ctx)
        pendingZoom?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            val uid = Repo.uid() ?: return@Runnable
            val doc = Repo.memoDoc(uid) ?: return@Runnable
            doc.set(
                mapOf(
                    "zoom" to nz.toDouble(),
                    "updatedBy" to deviceId,
                    "updatedAt" to FieldValue.serverTimestamp()
                ),
                SetOptions.merge()
            )
        }
        pendingZoom = r
        handler.postDelayed(r, 400)
    }

    /** メモ画面の回転角を変えて全端末へ同期する。 */
    fun setRot(ctx: Context, deg: Int) {
        val nd = ((deg % 360) + 360) % 360
        if (nd == rot) return
        rot = nd
        persist(ctx)
        val uid = Repo.uid() ?: return
        val doc = Repo.memoDoc(uid) ?: return
        doc.set(
            mapOf(
                "rot" to nd,
                "updatedBy" to deviceId,
                "updatedAt" to FieldValue.serverTimestamp()
            ),
            SetOptions.merge()
        )
    }

    /** 共有メモ／共有キーボードを開いたことを宣言する（排他利用：後から開いた端末が優先）。 */
    /** 引き継ぎ時：サーバーの最新内容とキャレット位置を取り込む（未送信の自分の編集がある場合はそちらを優先）。 */
    fun refreshFromServer(ctx: Context) {
        if (dirty) return
        val uid = Repo.uid() ?: return
        val doc = Repo.memoDoc(uid) ?: return
        doc.get(com.google.firebase.firestore.Source.SERVER).addOnSuccessListener { snap ->
            if (dirty || !snap.exists()) return@addOnSuccessListener
            val t = snap.getString("text")
            val c = snap.getLong("caret")?.toInt()
            var changed = false
            if (t != null && t != text) {
                text = t
                lastSent = t
                undoStack.clear(); redoStack.clear()
                undoStack.add(HistState(t, c ?: caret))
                changed = true
            }
            if (c != null) {
                val nc = c.coerceIn(0, text.length)
                if (nc != caret) { caret = nc; changed = true }
                lastSentCaret = caret
            }
            val ss = snap.getLong("selStart")?.toInt()
            val se = snap.getLong("selEnd")?.toInt()
            if (ss != null && se != null) {
                val nss = ss.coerceIn(0, text.length)
                val nse = se.coerceIn(nss, text.length)
                if (nss != selStart || nse != selEnd) { selStart = nss; selEnd = nse; changed = true }
                lastSentSel = selStart.toString() + ":" + selEnd
            }
            val rc = snap.getString("clip")
            if (rc != null && rc != clip) {
                clip = rc
                clipBy = snap.getString("clipBy") ?: ""
            }
            val z = snap.getDouble("zoom")?.toFloat()
            if (z != null) {
                val nz = z.coerceIn(0.6f, 4f)
                if (nz != zoom) { zoom = nz; fontSp = 18f * zoom; changed = true }
            }
            val rr = snap.getLong("rot")?.toInt()
            if (rr != null) {
                val nr = ((rr % 360) + 360) % 360
                if (nr != rot) { rot = nr; changed = true }
            }
            if (changed) {
                persist(ctx)
                onRemoteUpdate?.invoke()
                onHistoryChanged?.invoke()
            }
        }
    }

    fun claimScreen(ctx: Context, kind: String) {
        val uid = Repo.uid() ?: return
        val doc = Repo.memoDoc(uid) ?: return
        val now = TimeSync.now(ctx)
        val patch = if (kind == "memo") {
            memoHolder = deviceId; memoHolderAt = now
            mapOf("memoHolder" to deviceId, "memoHolderAt" to now)
        } else {
            kbdHolder = deviceId; kbdHolderAt = now
            mapOf("kbdHolder" to deviceId, "kbdHolderAt" to now)
        }
        doc.set(patch, SetOptions.merge())
    }

    /** 自分が開いた時刻より後に他の端末が開いていたら true（この画面は閉じる）。 */
    fun screenTakenOver(kind: String, since: Long): Boolean =
        if (kind == "memo") memoHolder.isNotEmpty() && memoHolder != deviceId && memoHolderAt > since
        else kbdHolder.isNotEmpty() && kbdHolder != deviceId && kbdHolderAt > since
}

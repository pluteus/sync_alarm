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
    var fontSp: Float = 18f

    private var dirty = false
    private var lastSent: String = ""
    private var reg: ListenerRegistration? = null
    private var started = false
    private var deviceId: String = ""
    private val handler = Handler(Looper.getMainLooper())
    private var pendingWrite: Runnable? = null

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
        fontSp = p.getFloat("fontSp", 18f)
        reg = doc.addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) return@addSnapshotListener
            val t = snap.getString("text") ?: return@addSnapshotListener
            val by = snap.getString("updatedBy")
            if (by != null && by == deviceId) return@addSnapshotListener // 自分のエコー
            if (t == lastSent) return@addSnapshotListener
            if (dirty) return@addSnapshotListener // 編集中はローカル優先
            text = t
            lastSent = t
            if (caret > text.length) caret = text.length
            persist(ctx)
            onRemoteUpdate?.invoke()
        }
    }

    private fun persist(ctx: Context) {
        prefs(ctx).edit().putString("text", text).putFloat("fontSp", fontSp).apply()
    }

    fun setLocal(ctx: Context, newText: String, newCaret: Int) {
        text = newText
        caret = newCaret.coerceIn(0, text.length)
        persist(ctx)
        dirty = true
        onSyncState?.invoke("同期待ち…")
        pendingWrite?.let { handler.removeCallbacks(it) }
        val r = Runnable { flush(ctx) }
        pendingWrite = r
        handler.postDelayed(r, 350)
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
        doc.set(
            mapOf(
                "text" to writing,
                "updatedBy" to deviceId,
                "updatedAt" to FieldValue.serverTimestamp()
            ),
            SetOptions.merge()
        ).addOnSuccessListener {
            lastSent = writing
            if (text == writing) dirty = false
            onSyncState?.invoke("同期済み")
        }.addOnFailureListener {
            onSyncState?.invoke("同期できませんでした")
        }
    }

    fun saveFont(ctx: Context) {
        prefs(ctx).edit().putFloat("fontSp", fontSp).apply()
    }
}

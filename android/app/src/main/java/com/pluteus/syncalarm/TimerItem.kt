package com.pluteus.syncalarm

import com.google.firebase.firestore.DocumentSnapshot

/**
 * タイマー1件。Firestore の構造は PWA版と同一：
 * users/{uid}/timers/{id} = { label, hours, minutes, durationMs, endsAtMs, createdBy }
 * endsAtMs（終了予定の絶対時刻）を全端末で共有し、各端末が残り時間を数える。
 * endsAtMs = 0 は「開始待ち」：追加・保存しただけでは始まらず、「開始」で endsAtMs が入る。
 */
data class TimerItem(
    val id: String,
    val label: String,
    val durationMs: Long,
    val endsAtMs: Long,
    val pausedMs: Long = 0L // 一時停止中の残り時間（0 = 一時停止していない）
) {
    /** 鳴動画面などに表示する設定時間（H:MM 形式）。 */
    fun durationText(): String {
        val h = durationMs / 3600000
        val m = durationMs % 3600000 / 60000
        return "%d:%02d".format(h, m)
    }

    companion object {
        fun fromDoc(d: DocumentSnapshot): TimerItem = TimerItem(
            id = d.id,
            label = d.getString("label") ?: "",
            durationMs = (d.get("durationMs") as? Number)?.toLong() ?: 0L,
            endsAtMs = (d.get("endsAtMs") as? Number)?.toLong() ?: 0L,
            pausedMs = (d.get("pausedMs") as? Number)?.toLong() ?: 0L
        )
    }
}

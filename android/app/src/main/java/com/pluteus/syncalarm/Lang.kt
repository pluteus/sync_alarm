package com.pluteus.syncalarm

import android.content.Context

/**
 * 表示言語（日本語が原文、ENは日本語→英語の対応表）。設定は端末ごと（Prefs.lang）。
 * 対応していない文字列は日本語のまま返る。
 */
object Lang {
    private val EN = mapOf(
        "アラーム" to "Alarms",
        "有効のみ" to "Enabled only",
        "オフラインのため開けません" to "Cannot open while offline",
        "更新" to "Update",
        "現在のバージョン" to "Current version",
        "更新を確認" to "Check for updates",
        "インストール" to "Install",
        "確認中…" to "Checking…",
        "最新バージョンです。" to "You are up to date.",
        "新しいバージョンがあります。" to "A new version is available.",
        "確認に失敗しました（オフライン？）。" to "Check failed (offline?).",
        "開始中のみ" to "Running only",
        "有効なアラームはありません。" to "No enabled alarms.",
        "開始中のタイマーはありません。" to "No running timers.",
        "タイマー" to "Timers",
        "＋ アラームを追加" to "＋ Add alarm",
        "＋ タイマーを追加" to "＋ Add timer",
        "テスト鳴動（15秒・全端末）" to "Test ring (15s · all devices)",
        "テスト振動（15秒・全端末）" to "Test vibration (15s · all devices)",
        "次のアラームはありません" to "No upcoming alarm",
        "編集" to "Edit",
        "削除" to "Delete",
        "リセット" to "Reset",
        "位置アラーム" to "Location alarms",
        "＋ 位置アラームを追加" to "＋ Add location alarm",
        "位置アラームを追加" to "Add location alarm",
        "位置アラームを編集" to "Edit location alarm",
        "位置アラームはありません。" to "No location alarms.",
        "有効な位置アラームはありません。" to "No enabled location alarms.",
        "半径" to "Radius ",
        "再使用" to "Reuse",
        "開始" to "Start",
        "残" to "left",
        "くり返し" to "repeat",
        "毎日" to "Every day",
        "平日" to "Weekdays",
        "一回のみ" to "One-time",
        "一回のみ（終了）" to "One-time (done)",
        "（ラベルなし）" to "(no label)",
        "このアラームを削除しますか？" to "Delete this alarm?",
        "このタイマーを削除しますか？" to "Delete this timer?",
        "キャンセル" to "Cancel",
        "設定" to "Settings",
        "閉じる" to "Close",
        "標準" to "Standard",
        "確実に鳴らすための許可" to "Reliable ringing",
        "接続中の端末" to "Connected devices",
        "表示言語設定" to "Language",
        "停止" to "Stop",
        "一時停止" to "Pause",
        "再開" to "Resume",
        "行を削除" to "Delete line",
        "テーマ" to "Theme",
        "ダーク" to "Dark",
        "ライト" to "Light",
        "この端末の名前" to "Device name",
        "保存" to "Save",
        "鳴動" to "Sound",
        "ログアウト" to "Log out",
        "アカウント・Firebase" to "Account · Firebase",
        "端末名を保存しました" to "Device name saved",
        "読み込み中…" to "Loading…",
        "接続中" to "Online",
        "最終確認" to "Last seen",
        "（この端末）" to " (this device)",
        "（名前なし）" to "(no name)",
        "端末情報はまだありません" to "No device info yet",
        "ログイン中：" to "Signed in: "
    )

    fun s(ctx: Context, ja: String): String =
        if (Prefs.lang(ctx) == "en") EN[ja] ?: ja else ja

    val DAYNAMES_JA = listOf("日", "月", "火", "水", "木", "金", "土")
    val DAYNAMES_EN = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")

    fun dayNames(ctx: Context): List<String> =
        if (Prefs.lang(ctx) == "en") DAYNAMES_EN else DAYNAMES_JA
}

package com.pluteus.syncalarm

import android.content.Context
import android.os.Build

/** 端末ローカルの設定（PWA版の localStorage 相当）。 */
object Prefs {
    private const val FILE = "syncalarm_prefs"
    private const val KEY_DEV_ID = "deviceId"
    private const val KEY_DEV_NAME = "deviceName"
    private const val KEY_SOUND = "soundEnabled"
    private const val KEY_TRACK = "trackName"
    private const val KEY_TIME_SERVER = "timeServer"
    private const val KEY_LOCAL_FILES = "localBgmFiles"
    private const val KEY_LANG = "lang"
    private const val KEY_THEME = "uiTheme"
    private const val KEY_MEMO_RES_W = "memoResW"
    private const val KEY_MEMO_GUT_W = "memoGutW"
    private const val KEY_UPDATE_PROMPTED = "updatePrompted"
    private const val KEY_SEC_CLOSED = "secClosed"
    private const val KEY_TIMER_H = "lastTimerHours"
    private const val KEY_TIMER_M = "lastTimerMinutes"
    private const val KEY_HOLO_POS = "holoPosition"
    private const val KEY_TIME_OFFSET = "timeOffsetMs"
    private const val KEY_TIME_STATUS = "timeSyncStatus"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun deviceId(ctx: Context): String {
        val s = sp(ctx)
        var id = s.getString(KEY_DEV_ID, null)
        if (id == null) {
            id = "dev-" + java.util.UUID.randomUUID().toString().replace("-", "").take(12)
            s.edit().putString(KEY_DEV_ID, id).apply()
        }
        return id
    }

    fun deviceName(ctx: Context): String =
        sp(ctx).getString(KEY_DEV_NAME, null) ?: (Build.MODEL ?: "Android")

    fun setDeviceName(ctx: Context, name: String) {
        sp(ctx).edit().putString(KEY_DEV_NAME, name).apply()
    }

    /** 音ON/OFF（デフォルトON）。バイブレーションはこの設定に関わらず鳴動時に作動する（PWA版と同じ仕様）。 */
    fun soundEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_SOUND, true)

    fun setSoundEnabled(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_SOUND, on).apply()
    }

    /** 鳴動曲のファイル名（全端末で同期する設定の端末側キャッシュ）。空＝ビープ音。 */
    fun trackName(ctx: Context): String = sp(ctx).getString(KEY_TRACK, null) ?: ""

    fun setTrackName(ctx: Context, name: String) {
        sp(ctx).edit().putString(KEY_TRACK, name).apply()
    }

    /** この端末が持っている端末内ファイル（P2P同期対象）の裸ファイル名一覧。 */
    fun localFiles(ctx: Context): Set<String> =
        sp(ctx).getStringSet(KEY_LOCAL_FILES, emptySet()) ?: emptySet()

    fun addLocalFile(ctx: Context, bareName: String) {
        val next = localFiles(ctx).toMutableSet()
        next.add(bareName)
        sp(ctx).edit().putStringSet(KEY_LOCAL_FILES, next).apply()
    }

    fun removeLocalFile(ctx: Context, bareName: String) {
        val next = localFiles(ctx).toMutableSet()
        next.remove(bareName)
        sp(ctx).edit().putStringSet(KEY_LOCAL_FILES, next).apply()
    }

    /** 表示言語（この端末のみ）："ja" / "en"。 */
    fun lang(ctx: Context): String =
        if (sp(ctx).getString(KEY_LANG, "ja") == "en") "en" else "ja"

    fun setLang(ctx: Context, lang: String) {
        sp(ctx).edit().putString(KEY_LANG, if (lang == "en") "en" else "ja").apply()
    }

    /** UIテーマ（この端末のみ）："dark"（既定） / "light"。 */
    fun uiTheme(ctx: Context): String =
        if (sp(ctx).getString(KEY_THEME, "dark") == "light") "light" else "dark"

    fun setUiTheme(ctx: Context, theme: String) {
        sp(ctx).edit().putString(KEY_THEME, if (theme == "light") "light" else "dark").apply()
    }

    /** メモ画面の計算結果列の幅（dp、この端末のみ）。 */
    fun memoResW(ctx: Context): Float = sp(ctx).getFloat(KEY_MEMO_RES_W, 122f)

    fun setMemoResW(ctx: Context, wDp: Float) {
        sp(ctx).edit().putFloat(KEY_MEMO_RES_W, wDp).apply()
    }

    /** メモ画面の行番号列の手動幅（dp、0 = 自動のみ）。 */
    fun memoGutW(ctx: Context): Float = sp(ctx).getFloat(KEY_MEMO_GUT_W, 0f)

    fun setMemoGutW(ctx: Context, wDp: Float) {
        sp(ctx).edit().putFloat(KEY_MEMO_GUT_W, wDp).apply()
    }

    /** 更新APKの通知を出した最後のバージョン（同じバージョンでは繰り返し促さない）。 */
    fun updatePrompted(ctx: Context): String = sp(ctx).getString(KEY_UPDATE_PROMPTED, "") ?: ""

    fun setUpdatePrompted(ctx: Context, v: String) {
        sp(ctx).edit().putString(KEY_UPDATE_PROMPTED, v).apply()
    }

    /** メイン画面で折りたたまれているセクション（"a"=アラーム / "t"=タイマー）。既定は全て表示。 */
    fun secClosed(ctx: Context): Set<String> =
        sp(ctx).getStringSet(KEY_SEC_CLOSED, emptySet()) ?: emptySet()

    fun setSecClosed(ctx: Context, key: String, closed: Boolean) {
        val next = secClosed(ctx).toMutableSet()
        if (closed) next.add(key) else next.remove(key)
        sp(ctx).edit().putStringSet(KEY_SEC_CLOSED, next).apply()
    }

    /** セクション折りたたみ3段階（0=全表示 / 1=有効・開始中のみ / 2=全部折りたたむ）。 */
    fun secFold(ctx: Context, key: String): Int {
        val p = sp(ctx)
        val k = "secFold_$key"
        if (p.contains(k)) return p.getInt(k, 0).coerceIn(0, 2)
        return if (secClosed(ctx).contains(key)) 2 else 0 // 旧形式から移行
    }

    fun setSecFold(ctx: Context, key: String, v: Int) {
        sp(ctx).edit().putInt("secFold_$key", v.coerceIn(0, 2)).apply()
    }

    /** ポータル表示（試作）の柱寸法・立てかけ角度・左右反転。 */
    fun portalPillarWCm(ctx: Context): Float =
        sp(ctx).getFloat("portalPillarWCm", 7f).let { if (it == 20f) 7f else it } // 旧既定値から移行
    fun portalPillarHCm(ctx: Context): Float =
        sp(ctx).getFloat("portalPillarHCm", 15.5f).let { if (it == 40f) 15.5f else it }
    fun portalLeanDeg(ctx: Context): Float =
        sp(ctx).getFloat("portalLeanDeg", 90f).let { if (it == 15f) 90f else it }
    fun portalFlipX(ctx: Context): Boolean = sp(ctx).getBoolean("portalFlipX", false)
    fun setPortal(ctx: Context, wCm: Float, hCm: Float, leanDeg: Float, flipX: Boolean) {
        sp(ctx).edit()
            .putFloat("portalPillarWCm", wCm.coerceIn(5f, 100f))
            .putFloat("portalPillarHCm", hCm.coerceIn(10f, 200f))
            .putFloat("portalLeanDeg", leanDeg.coerceIn(0f, 90f))
            .putBoolean("portalFlipX", flipX)
            .apply()
    }

    /** 時刻サーバー（全端末で同期する設定の端末側キャッシュ）。 */
    fun timeServer(ctx: Context): String =
        sp(ctx).getString(KEY_TIME_SERVER, null) ?: TimeSync.DEFAULT_SERVER

    fun setTimeServer(ctx: Context, server: String) {
        sp(ctx).edit().putString(KEY_TIME_SERVER, server).apply()
    }

    /** タイマーの前回設定（次回追加時のデフォルト。全端末で同期する設定の端末側キャッシュ）。 */
    fun lastTimerHours(ctx: Context): Int = sp(ctx).getInt(KEY_TIMER_H, 0)

    fun lastTimerMinutes(ctx: Context): Int = sp(ctx).getInt(KEY_TIMER_M, 10)

    fun setLastTimer(ctx: Context, h: Int, m: Int) {
        sp(ctx).edit().putInt(KEY_TIMER_H, h).putInt(KEY_TIMER_M, m).apply()
    }

    /** ホログラム表示でこの端末が担当する向き（front/back/right/left、端末ごと）。 */
    fun holoPosition(ctx: Context): String = sp(ctx).getString(KEY_HOLO_POS, null) ?: "front"

    fun setHoloPosition(ctx: Context, pos: String) {
        sp(ctx).edit().putString(KEY_HOLO_POS, pos).apply()
    }

    /** 時刻のずれ（正しい時刻 − 端末時刻、ミリ秒）。TimeSync.calibrate が更新する。 */
    fun timeOffsetMs(ctx: Context): Long = sp(ctx).getLong(KEY_TIME_OFFSET, 0L)

    fun setTimeOffsetMs(ctx: Context, ms: Long) {
        sp(ctx).edit().putLong(KEY_TIME_OFFSET, ms).apply()
    }

    /** 最後に成功した時刻同期の表示用ステータス。 */
    fun timeSyncStatus(ctx: Context): String = sp(ctx).getString(KEY_TIME_STATUS, null) ?: ""

    fun setTimeSyncStatus(ctx: Context, s: String) {
        sp(ctx).edit().putString(KEY_TIME_STATUS, s).apply()
    }
}

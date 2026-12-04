package com.pluteus.syncalarm

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate

/** アプリ起動時に、保存済みのUIテーマ（ダーク／ライト）を適用する。 */
class SyncAlarmApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(
            if (Prefs.uiTheme(this) == "light") AppCompatDelegate.MODE_NIGHT_NO
            else AppCompatDelegate.MODE_NIGHT_YES
        )
    }
}

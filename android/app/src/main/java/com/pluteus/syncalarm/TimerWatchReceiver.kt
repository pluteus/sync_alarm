package com.pluteus.syncalarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * タイマーの定期確認用レシーバ。
 * AlarmManager（AlarmScheduler.armTimerWatch）から起こされ、タイマー一覧の同期を
 * SyncWorker に任せる。同期のたびに次回の確認が再予約される。
 * これにより、他端末で開始されたタイマーもアプリが閉じている間に発見して
 * setAlarmClock で登録でき、スリープ中でも鳴動するようになる。
 */
class TimerWatchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        SyncWorker.enqueueOneTime(context)
    }
}

package com.pluteus.syncalarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * AlarmManager への正確なアラーム登録。
 * setAlarmClock（時計アラーム扱い）を使うため、スリープ中・Doze中でも時刻どおりに発火する。
 * 発火先は RingService への ForegroundService PendingIntent（Android 12以降でも
 * 正確アラームからのフォアグラウンドサービス起動は許可されている）。
 */
object AlarmScheduler {
    private const val SP = "sched_state"
    private const val KEY_IDS = "scheduled_ids"
    private const val KEY_TIMER_IDS = "scheduled_timer_ids"
    private const val KEY_PREP_IDS = "scheduled_prep_ids"
    private const val KEY_TIMER_PREP_IDS = "scheduled_timer_prep_ids"
    private const val SNOOZE_CODE = -1001

    /** 鳴動前準備（PrepReceiver）の PendingIntent。 */
    private fun prepPending(ctx: Context, key: String): PendingIntent {
        val intent = Intent(ctx, PrepReceiver::class.java).setAction("com.pluteus.syncalarm.PREP")
        return PendingIntent.getBroadcast(
            ctx, ("prep:" + key).hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** 鳴動の90秒前に準備アラームを登録する（過去なら登録しない）。 */
    private fun schedulePrep(ctx: Context, am: AlarmManager, key: String, ringAt: Long, now: Long, newIds: MutableSet<String>) {
        val prepAt = ringAt - 90_000
        if (prepAt <= now) return
        val pi = prepPending(ctx, key)
        val atDev = TimeSync.toDeviceTime(ctx, prepAt)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atDev, pi)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, atDev, pi)
            }
        } catch (e: Exception) {
        }
        newIds.add(key)
    }

    /** 不要になった準備アラームを取り消し、登録済みキー集合を保存する。 */
    private fun syncPreps(ctx: Context, am: AlarmManager, sp: android.content.SharedPreferences, spKey: String, newIds: Set<String>) {
        val oldIds = sp.getStringSet(spKey, emptySet())?.toSet() ?: emptySet()
        for (key in oldIds - newIds) {
            val pi = prepPending(ctx, key)
            try { am.cancel(pi) } catch (e: Exception) { }
            pi.cancel()
        }
        sp.edit().putStringSet(spKey, newIds).apply()
    }

    private fun ringIntent(ctx: Context, alarmId: String?, time: String, label: String, kind: String): Intent =
        Intent(ctx, RingService::class.java).apply {
            action = RingService.ACTION_RING
            putExtra(RingService.EXTRA_ALARM_ID, alarmId)
            putExtra(RingService.EXTRA_TIME, time)
            putExtra(RingService.EXTRA_LABEL, label)
            putExtra(RingService.EXTRA_KIND, kind)
        }

    private fun pending(ctx: Context, code: Int, intent: Intent): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getForegroundService(ctx, code, intent, flags)
    }

    fun rescheduleAll(ctx: Context, alarms: List<AlarmItem>) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
        val oldIds = sp.getStringSet(KEY_IDS, emptySet())?.toSet() ?: emptySet()
        // 発火時刻は補正済み時刻で計算し、AlarmManager へ渡す直前に端末時刻へ変換する
        val now = TimeSync.now(ctx)
        val newIds = mutableSetOf<String>()
        val prepIds = mutableSetOf<String>()

        for (a in alarms) {
            if (!a.enabled) continue
            val at = a.nextFire(now) ?: continue
            val pi = pending(ctx, a.id.hashCode(), ringIntent(ctx, a.id, a.time, a.label, "alarm"))
            scheduleExact(ctx, am, TimeSync.toDeviceTime(ctx, at), pi)
            newIds.add(a.id)
            schedulePrep(ctx, am, a.id, at, now, prepIds)
        }
        syncPreps(ctx, am, sp, KEY_PREP_IDS, prepIds)
        // 消えた／無効になったアラームを取り消す（extrasは PendingIntent の同一判定に含まれない）
        for (id in oldIds - newIds) {
            val pi = pending(ctx, id.hashCode(), Intent(ctx, RingService::class.java).apply { action = RingService.ACTION_RING })
            try { am.cancel(pi) } catch (e: Exception) { }
            pi.cancel()
        }
        sp.edit().putStringSet(KEY_IDS, newIds).apply()
    }

    /** タイマーは終了予定時刻（絶対時刻）にそのまま登録する。過去のものは登録しない。 */
    fun rescheduleTimers(ctx: Context, timers: List<TimerItem>) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
        val oldIds = sp.getStringSet(KEY_TIMER_IDS, emptySet())?.toSet() ?: emptySet()
        val now = TimeSync.now(ctx)
        val newIds = mutableSetOf<String>()
        val prepIds = mutableSetOf<String>()

        for (t in timers) {
            if (t.endsAtMs <= now) continue
            val pi = pending(ctx, ("timer:" + t.id).hashCode(), ringIntent(ctx, t.id, t.durationText(), t.label.ifEmpty { "タイマー" }, "timer"))
            scheduleExact(ctx, am, TimeSync.toDeviceTime(ctx, t.endsAtMs), pi)
            newIds.add(t.id)
            schedulePrep(ctx, am, "timer:" + t.id, t.endsAtMs, now, prepIds)
        }
        syncPreps(ctx, am, sp, KEY_TIMER_PREP_IDS, prepIds)
        for (id in oldIds - newIds) {
            val pi = pending(ctx, ("timer:" + id).hashCode(), Intent(ctx, RingService::class.java).apply { action = RingService.ACTION_RING })
            try { am.cancel(pi) } catch (e: Exception) { }
            pi.cancel()
        }
        sp.edit().putStringSet(KEY_TIMER_IDS, newIds).apply()
        // 他端末で始まったタイマーを取りこぼさないよう、定期確認を予約しておく
        armTimerWatch(ctx, newIds.isNotEmpty())
    }

    private fun timerWatchPending(ctx: Context): PendingIntent {
        val intent = Intent(ctx, TimerWatchReceiver::class.java).setAction("com.pluteus.syncalarm.TIMER_WATCH")
        return PendingIntent.getBroadcast(
            ctx, -2002, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * タイマーの定期確認（TimerWatchReceiver → SyncWorker で一覧を同期し直す）。
     * 動作中のタイマーがある間は3分間隔、無いときは10分間隔で発見用に回す。
     * AlarmManager の正確アラームで起こすので、スリープ中でもほぼ時刻どおりに確認できる。
     */
    fun armTimerWatch(ctx: Context, soon: Boolean) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val at = System.currentTimeMillis() + if (soon) 3 * 60_000L else 10 * 60_000L
        val pi = timerWatchPending(ctx)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pi)
            }
        } catch (e: Exception) {
            try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) } catch (e2: Exception) { }
        }
    }

    /** atMillis は補正済み時刻基準。AlarmManager へは端末時刻に変換して渡す。 */
    fun scheduleSnooze(ctx: Context, atMillis: Long, timeText: String, label: String, kind: String = "snooze") {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = pending(ctx, SNOOZE_CODE, ringIntent(ctx, null, timeText, label, kind))
        scheduleExact(ctx, am, TimeSync.toDeviceTime(ctx, atMillis), pi)
    }

    fun cancelSnooze(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = pending(ctx, SNOOZE_CODE, Intent(ctx, RingService::class.java).apply { action = RingService.ACTION_RING })
        try { am.cancel(pi) } catch (e: Exception) { }
        pi.cancel()
    }

    private fun scheduleExact(ctx: Context, am: AlarmManager, at: Long, pi: PendingIntent) {
        val show = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } else {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), pi)
            }
        } catch (e: SecurityException) {
            try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) } catch (e2: Exception) { }
        }
    }
}

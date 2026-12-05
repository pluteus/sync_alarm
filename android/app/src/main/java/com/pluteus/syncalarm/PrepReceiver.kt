package com.pluteus.syncalarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** 鳴動の約90秒前に AlarmManager から起こされ、時刻同期と曲の読み込みを行う。 */
class PrepReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                LogStore.init(context)
                RingPrep.run(context)
            } catch (e: Exception) {
            } finally {
                pending.finish()
            }
        }
    }
}

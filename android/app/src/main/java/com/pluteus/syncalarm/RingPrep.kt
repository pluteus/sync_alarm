package com.pluteus.syncalarm

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 鳴動前の自動準備：時刻同期（SNTP）と曲ファイルの読み込みを済ませておき、
 * 全端末が同じ瞬間に、同じ曲で鳴れるようにする。
 */
object RingPrep {
    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        try {
            TimeSync.calibrate(ctx, Prefs.timeServer(ctx))
        } catch (e: Exception) {
        }
        val t = Prefs.trackName(ctx)
        if (t.isNotEmpty() && !Bgm.exists(ctx, t)) {
            if (Bgm.isLocal(t)) {
                CloudFiles.downloadBgm(ctx, t.removePrefix("local:")) { }
            } else {
                Bgm.ensureDownloaded(ctx, t)
            }
        }
        LogStore.add("読込", "鳴動前の準備をしました（時刻同期・曲の読み込み）")
    }
}

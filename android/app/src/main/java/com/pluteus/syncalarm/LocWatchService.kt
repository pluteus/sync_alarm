package com.pluteus.syncalarm

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.ListenerRegistration
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 位置アラームの見張り。有効な位置アラームがある間だけ前面サービスで位置を取り、
 * 範囲外→範囲内に入ったら全端末へ鳴動を送って自動でオフにする。
 */
class LocWatchService : Service(), LocationListener {
    private var reg: ListenerRegistration? = null
    private var stateReg: ListenerRegistration? = null
    private var locRinging = false // 位置アラーム鳴動中は見張りを止めない（他端末検知分も鳴らすため）
    private var handledRingKey = ""
    private var items: List<LocAlarmItem> = emptyList()
    private val inside = HashMap<String, Boolean>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL, "位置アラーム見張り", NotificationManager.IMPORTANCE_LOW)
        )
        val notif = Notification.Builder(this, CHANNEL)
            .setContentTitle("位置アラーム見張り中")
            .setContentText("指定位置の範囲に入ると鳴ります")
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        val uid = Repo.uid()
        if (uid == null) { stopSelf(); return }
        reg = Repo.locCol(uid)?.addSnapshotListener { snap, _ ->
            if (snap == null) return@addSnapshotListener
            items = snap.documents.map { LocAlarmItem.fromDoc(it) }
            if (items.none { it.enabled } && !locRinging) stopSelf()
        }
        // 他の端末が位置アラームを検知したら、この端末も鳴らす（全端末鳴動・振動のみ）。
        // 停止はどの端末からでも state 経由で全端末に伝わる。
        stateReg = Repo.stateDoc(uid)?.addSnapshotListener { snap, _ ->
            if (snap == null) return@addSnapshotListener
            val ringing = snap.getBoolean("ringing") == true && snap.getString("ringKind") == "loc"
            val wasRinging = locRinging
            locRinging = ringing
            if (ringing) {
                val key = (snap.getString("alarmId") ?: "") + "@" + (snap.getLong("startedAtMs") ?: 0L)
                if (key != handledRingKey && !RingService.isRinging) {
                    handledRingKey = key
                    val i = Intent(this, RingService::class.java).apply {
                        action = RingService.ACTION_RING
                        putExtra(RingService.EXTRA_ALARM_ID, snap.getString("alarmId"))
                        putExtra(RingService.EXTRA_TIME, snap.getString("timeText") ?: "")
                        putExtra(RingService.EXTRA_LABEL, snap.getString("label") ?: "位置アラーム")
                        putExtra(RingService.EXTRA_KIND, "loc")
                        putExtra(RingService.EXTRA_FROM_STATE, true)
                    }
                    try { ContextCompat.startForegroundService(this, i) } catch (e: Exception) { }
                }
            } else if (wasRinging && items.none { it.enabled }) {
                // 鳴動が終わり、有効な位置アラームも無ければ見張りを終了する
                // （起動直後の初期スナップショットでは止めない）
                stopSelf()
            }
        }
        startLocation()
    }

    private fun startLocation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) { stopSelf(); return }
        val lm = getSystemService(LocationManager::class.java) ?: return
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (lm.isProviderEnabled(p)) lm.requestLocationUpdates(p, 10000L, 20f, this)
            } catch (_: Exception) { }
        }
    }

    override fun onLocationChanged(loc: Location) {
        val uid = Repo.uid() ?: return
        for (a in items) {
            if (!a.enabled) continue
            val nowInside = distM(loc.latitude, loc.longitude, a.lat, a.lng) <= a.radiusM
            val was = inside[a.id]
            inside[a.id] = nowInside
            if (nowInside && was == false) fire(uid, a)
        }
    }

    private fun fire(uid: String, a: LocAlarmItem) {
        Repo.locCol(uid)?.document(a.id)?.update(
            mapOf("enabled" to false, "finishedAt" to FieldValue.serverTimestamp())
        )
        val timeText = "📍 半径" + a.radiusM + "m以内"
        // RingService が state/current へ ringing=true・ringKind=loc を書き、
        // 他の全端末も鳴り始める（振動のみ）。停止も全端末へ伝わる。
        val i = Intent(this, RingService::class.java).apply {
            action = RingService.ACTION_RING
            putExtra(RingService.EXTRA_ALARM_ID, a.id)
            putExtra(RingService.EXTRA_TIME, timeText)
            putExtra(RingService.EXTRA_LABEL, a.label)
            putExtra(RingService.EXTRA_KIND, "loc")
        }
        ContextCompat.startForegroundService(this, i)
    }

    override fun onDestroy() {
        reg?.remove()
        stateReg?.remove()
        try { getSystemService(LocationManager::class.java)?.removeUpdates(this) } catch (_: Exception) { }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "locwatch"
        private const val NOTIF_ID = 4711

        fun distM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
            val r = 6371000.0
            val p = Math.PI / 180
            val a = sin((lat2 - lat1) * p / 2).let { it * it } +
                cos(lat1 * p) * cos(lat2 * p) * sin((lng2 - lng1) * p / 2).let { it * it }
            return 2 * r * asin(sqrt(a))
        }

        /** 有効な位置アラームがあるときだけ見張りを開始する。 */
        fun sync(ctx: Context, items: List<LocAlarmItem>) {
            if (items.any { it.enabled } &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
            ) {
                ContextCompat.startForegroundService(ctx, Intent(ctx, LocWatchService::class.java))
            }
        }
    }
}

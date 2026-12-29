package com.pluteus.syncalarm

import android.Manifest
import android.app.AlarmManager
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.graphics.BitmapFactory
import android.view.Gravity
import android.widget.CheckBox
import androidx.appcompat.app.AppCompatDelegate
import android.widget.EditText
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.TimePicker
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.ListenerRegistration
import com.pluteus.syncalarm.databinding.ActivityMainBinding
import com.pluteus.syncalarm.databinding.DialogAlarmBinding
import com.pluteus.syncalarm.databinding.DialogSettingsBinding
import com.pluteus.syncalarm.databinding.DialogTimerBinding
import com.pluteus.syncalarm.databinding.ItemAlarmBinding
import com.pluteus.syncalarm.databinding.ItemTimerBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private var netCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private var signInClient: GoogleSignInClient? = null
    private var alarms: List<AlarmItem> = emptyList()
    private var timers: List<TimerItem> = emptyList()
    private var locs: List<LocAlarmItem> = emptyList()
    private var locsReg: ListenerRegistration? = null
    private var timersReg: ListenerRegistration? = null
    private val timerRemainViews = mutableMapOf<String, TextView>()
    private var alarmsReg: ListenerRegistration? = null
    private var stateReg: ListenerRegistration? = null
    private var settingsReg: ListenerRegistration? = null
    private var holoReg: ListenerRegistration? = null
    private var devicesReg: ListenerRegistration? = null
    private var knownDeviceIds: Set<String>? = null // 新しい端末の接続検知用（初回が基準）
    private var mainResumed = false
    private var settingsSoundRefresh: (() -> Unit)? = null
    private var settingsTrackRefresh: (() -> Unit)? = null
    private var settingsTimeRefresh: (() -> Unit)? = null
    private var settingsP2pStatus: ((String) -> Unit)? = null

    // 端末内の音楽ファイルを選ぶランチャー（選んだ曲はクラウド経由で他の端末へ送られる）
    private val pickBgmFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onLocalBgmPicked(uri)
    }

    private fun onLocalBgmPicked(uri: Uri) {
        lifecycleScope.launch {
            val bare = withContext(Dispatchers.IO) { CloudFiles.registerLocalFile(this@MainActivity, uri) }
            if (bare == null) {
                Toast.makeText(this@MainActivity, "ファイルを取り込めませんでした", Toast.LENGTH_LONG).show()
                return@launch
            }
            val sel = "local:$bare"
            Prefs.setTrackName(this@MainActivity, sel)
            val u = Repo.uid()
            if (u != null) {
                lifecycleScope.launch { Repo.writeTrackName(u, sel, Prefs.deviceName(this@MainActivity)) }
            }
            settingsTrackRefresh?.invoke()
            Toast.makeText(
                this@MainActivity,
                "「$bare」を鳴動曲に設定しました。他の端末へはクラウド経由で送られます",
                Toast.LENGTH_LONG
            ).show()
        }
    }
    private var lastSyncRequestedAt: Long? = null
    private var stateMap: Map<String, Any?>? = null
    private val rewindSent = mutableSetOf<String>() // 鳴動後タイマーの巻き戻し送信済みキー (id@endsAtMs)
    private val handler = Handler(Looper.getMainLooper())
    private var testRingActive = false
    private var handledLocRingKey = "" // 位置アラーム全端末鳴動の重複開始防止
    private var updateChecked = false // Drive フォルダの更新APK確認は起動ごとに1回だけ

    private val dayNames = arrayOf("日", "月", "火", "水", "木", "金", "土")

    private val signInLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(res.data)
        try {
            val account = task.getResult(ApiException::class.java)
            val cred = GoogleAuthProvider.getCredential(account.idToken, null)
            Repo.auth()?.signInWithCredential(cred)?.addOnCompleteListener { t ->
                if (!t.isSuccessful) {
                    binding.signInError.text = "ログインに失敗しました：${t.exception?.message ?: ""}"
                }
            }
        } catch (e: Exception) {
            binding.signInError.text = "ログインに失敗しました：${e.message ?: ""}"
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            tickClock()
            handler.postDelayed(this, 250)
        }
    }
    private val heartbeat = object : Runnable {
        override fun run() {
            Repo.heartbeat(this@MainActivity)
            handler.postDelayed(this, 20000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        SyncWorker.enqueuePeriodic(this)

        LogStore.init(this)
        // AdMob テストバナー（メイン画面の下部のみ。鳴動画面には出さない）
        MobileAds.initialize(this) {}
        binding.adView.loadAd(AdRequest.Builder().build())
        binding.settingsBtn.setOnClickListener { showSettingsDialog() }
        // セクションの折りたたみ（見出しタップでアラーム行／タイマー行を表示・非表示）
        binding.alarmSecHead.setOnClickListener { toggleSec("a") }
        binding.timerSecHead.setOnClickListener { toggleSec("t") }
        binding.locSecHead.setOnClickListener { toggleSec("l") }
        applySecVisibility()
        applyLanguage()
        binding.memoBtn.setOnClickListener {
            if (isOnline()) startActivity(android.content.Intent(this, MemoActivity::class.java))
            else android.widget.Toast.makeText(this, Lang.s(this, "オフラインのため開けません"), android.widget.Toast.LENGTH_SHORT).show()
        }
        binding.kbdBtn.setOnClickListener {
            if (isOnline()) startActivity(android.content.Intent(this, KeyboardActivity::class.java))
            else android.widget.Toast.makeText(this, Lang.s(this, "オフラインのため開けません"), android.widget.Toast.LENGTH_SHORT).show()
        }
        applyOnlineState()
        // 接続状態の変化でメモ／キーボードボタンの灰色表示を切り替える
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        netCallback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) { runOnUiThread { applyOnlineState() } }
            override fun onLost(network: android.net.Network) { runOnUiThread { applyOnlineState() } }
        }
        cm?.registerDefaultNetworkCallback(netCallback!!)
        binding.storageBtn.setOnClickListener {
            startActivity(Intent(this, StorageActivity::class.java))
        }
        binding.logBtn.setOnClickListener {
            startActivity(android.content.Intent(this, LogActivity::class.java))
        }
        binding.holoBtn.setOnClickListener { startHologram() }
        binding.addBtn.setOnClickListener { showAlarmDialog(null) }
        binding.addTimerBtn.setOnClickListener { showTimerDialog() }
        binding.addLocBtn.setOnClickListener { showLocDialog(null) }
        binding.testBtn.setOnClickListener {
            val uid = Repo.uid() ?: return@setOnClickListener
            Repo.stateDoc(uid)?.set(
                mapOf(
                    "test" to mapOf("until" to (TimeSync.now(this) + 15000), "by" to Prefs.deviceName(this)),
                    "updatedAt" to FieldValue.serverTimestamp()
                ),
                com.google.firebase.firestore.SetOptions.merge()
            )
            Toast.makeText(this, "テスト鳴動を全端末に送りました（15秒）", Toast.LENGTH_SHORT).show()
        }
        binding.signInBtn.setOnClickListener {
            val client = signInClient ?: buildSignInClient()
            if (client == null) {
                binding.signInError.text = "Firebase設定（google-services.json）が未配置のためログインできません。README-ANDROID.md の手順を確認してください。"
                return@setOnClickListener
            }
            signInLauncher.launch(client.signInIntent)
        }

        val auth = Repo.auth()
        if (auth == null) {
            showSignIn("Firebase設定（google-services.json）が未配置です。README-ANDROID.md の手順で配置してください。")
            return
        }
        auth.addAuthStateListener { a ->
            val user = a.currentUser
            if (user == null) {
                showSignIn(null)
                stopMainListeners()
            } else {
                showMain()
                startMainListeners()
            }
        }
    }

    private fun buildSignInClient(): GoogleSignInClient? {
        return try {
            val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                .requestIdToken(getString(R.string.default_web_client_id))
                .requestEmail()
                .build()
            GoogleSignIn.getClient(this, gso).also { signInClient = it }
        } catch (e: Exception) {
            null
        }
    }

    private fun showSignIn(error: String?) {
        binding.signInLayout.visibility = View.VISIBLE
        binding.mainLayout.visibility = View.GONE
        if (error != null) binding.signInError.text = error
    }

    private fun showMain() {
        binding.signInLayout.visibility = View.GONE
        binding.mainLayout.visibility = View.VISIBLE
        requestNotificationPermission()
        updatePermWarning()
        // 起動時に Google Drive フォルダの更新APKを監視する（新しい版があれば促す）
        if (!updateChecked) {
            updateChecked = true
            lifecycleScope.launch {
                try { UpdateChecker.check(this@MainActivity) } catch (e: Exception) { }
            }
        }
    }

    override fun onDestroy() {
        netCallback?.let {
            try { getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(it) } catch (e: Exception) {}
        }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        applyOnlineState()
        mainResumed = true
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        updatePermWarning()
    }

    override fun onPause() {
        super.onPause()
        mainResumed = false
        handler.removeCallbacks(ticker)
    }

    /** ホログラム表示を全端末で開始する（PWA版の🧍と同じ state/holo 書き込み）。 */
    private fun startHologram() {
        val uid = Repo.uid() ?: return
        lifecycleScope.launch {
            val (model, _, flip) = Repo.fetchHoloSettings(uid)
            val pan = 0.0
            // キャラクター位置（offX / offZ）は前回終了時のまま保持する（現在の保存値を読み直して書き戻す）
            val curView = try {
                Repo.holoDoc(uid)?.get()?.await()?.get("view") as? Map<*, *>
            } catch (e: Exception) {
                null
            }
            val offX = (curView?.get("offX") as? Number)?.toDouble() ?: 0.0
            val offZ = (curView?.get("offZ") as? Number)?.toDouble() ?: 0.0
            val camDist = (curView?.get("camDist") as? Number)?.toDouble() ?: 0.0
            Repo.holoDoc(uid)?.set(
                mapOf(
                    "active" to true,
                    "model" to (model ?: "AliciaSolid.vrm"),
                    "flip" to flip,
                    "motion" to null,
                    "prep" to null,
                    "view" to mapOf("rotY" to 0.0, "camDist" to camDist, "pan" to pan, "offX" to offX, "offZ" to offZ, "fov" to 32.0, "topFov" to ((curView?.get("topFov") as? Number)?.toDouble() ?: 32.0), "scale" to 1.0),
                    "viewBy" to Prefs.deviceId(this@MainActivity),
                    "startedBy" to Prefs.deviceName(this@MainActivity),
                    "updatedAt" to FieldValue.serverTimestamp()
                ),
                com.google.firebase.firestore.SetOptions.merge()
            )
        }
        startActivity(Intent(this, HoloActivity::class.java))
    }

    private fun startMainListeners() {
        val uid = Repo.uid() ?: return
        val col = Repo.alarmsCol(uid) ?: return
        // 端末内ファイルのクラウド同期（Firestore分割保存）を初期化
        CloudFiles.init(this)
        // 起動時に、自分の端末内ファイルでクラウド側に不足があるものを送り直す
        CloudFiles.verifyOwnFiles(this)
        // 新しい端末の接続を検知したら、自分の端末内ファイルに不足があれば送り直す
        devicesReg?.remove()
        devicesReg = Repo.devicesCol(uid)?.addSnapshotListener { snap, _ ->
            if (snap == null) return@addSnapshotListener
            val ids = snap.documents.map { it.id }.toSet()
            val known = knownDeviceIds
            if (known == null) {
                knownDeviceIds = ids
            } else {
                val hasNew = ids.any { it !in known && it != Prefs.deviceId(this) }
                knownDeviceIds = ids
                if (hasNew) CloudFiles.verifyOwnFiles(this)
            }
        }
        // 共有メモの同期を開始
        MemoStore.start(this)
        CloudFiles.startTargetedWatch(this) // この端末宛てファイルはオンラインになった時点で受信開始
        CloudFiles.onStatus = { msg -> settingsP2pStatus?.invoke(msg) }
        alarmsReg?.remove()
        alarmsReg = col.addSnapshotListener { snap, _ ->
            if (snap == null) return@addSnapshotListener
            alarms = snap.documents.map { AlarmItem.fromDoc(it) }.sortedBy { it.time }
            renderAlarms()
            AlarmScheduler.rescheduleAll(this, alarms)
            tickClock()
        }
        val doc = Repo.stateDoc(uid)
        stateReg?.remove()
        stateReg = doc?.addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) { stateMap = null; renderStateMsg(); return@addSnapshotListener }
            stateMap = snap.data
            renderStateMsg()
            handleTestState()
            handleLocRingState()
        }
        val tCol = Repo.timersCol(uid)
        timersReg?.remove()
        timersReg = tCol?.addSnapshotListener { snap, _ ->
            if (snap == null) return@addSnapshotListener
            timers = snap.documents.map { TimerItem.fromDoc(it) }.sortedBy { it.endsAtMs }
            renderTimers()
            AlarmScheduler.rescheduleTimers(this, timers)
        }
        locsReg?.remove()
        locsReg = Repo.locCol(uid)?.addSnapshotListener { snap, _ ->
            if (snap == null) return@addSnapshotListener
            locs = snap.documents.map { LocAlarmItem.fromDoc(it) }
            renderLocs()
            LocWatchService.sync(this, locs)
        }
        // 同期設定（音ON/OFF・鳴動曲）：他端末で切り替えたらこの端末にも反映する
        val sDoc = Repo.settingsDoc(uid)
        settingsReg?.remove()
        settingsReg = sDoc?.addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) return@addSnapshotListener
            val v = snap.getBoolean("soundEnabled")
            if (v != null && v != Prefs.soundEnabled(this)) {
                Prefs.setSoundEnabled(this, v)
                settingsSoundRefresh?.invoke()
                applyLanguage() // テスト鳴動／テスト振動の表記を合わせる
            }
            val t = snap.getString("trackName")
            if (t != null && t != Prefs.trackName(this)) {
                Prefs.setTrackName(this, t)
                settingsTrackRefresh?.invoke()
                // 指定された曲はこの端末にも用意しておく（サーバー曲・端末内ファイルともダウンロード）
                if (t.isNotEmpty()) {
                    if (Bgm.isLocal(t)) {
                        if (!Bgm.exists(this, t)) {
                            CloudFiles.downloadBgm(this, t.removePrefix("local:")) { ok ->
                                if (ok) settingsTrackRefresh?.invoke()
                            }
                        }
                    } else {
                        lifecycleScope.launch { Bgm.ensureDownloaded(this@MainActivity, t) }
                    }
                }
            }
            val srv = snap.getString("timeServer")
            if (srv != null && srv != Prefs.timeServer(this)) {
                Prefs.setTimeServer(this, srv)
                settingsTimeRefresh?.invoke()
                lifecycleScope.launch {
                    TimeSync.calibrate(this@MainActivity, srv)
                    settingsTimeRefresh?.invoke()
                }
            }
            // タイマーの前回設定（次回追加時のデフォルト）も全端末で共有する
            val ltH = snap.getLong("lastTimerHours")
            val ltM = snap.getLong("lastTimerMinutes")
            if (ltH != null && ltM != null &&
                (ltH.toInt() != Prefs.lastTimerHours(this) || ltM.toInt() != Prefs.lastTimerMinutes(this))) {
                Prefs.setLastTimer(this, ltH.toInt(), ltM.toInt())
            }
            // 時刻の一斉同期リクエストを受けたら、この端末も補正し直す
            val syncReq = (snap.get("syncRequestedAt") as? Number)?.toLong()
            if (syncReq != null) {
                if (lastSyncRequestedAt != null && syncReq != lastSyncRequestedAt) {
                    lifecycleScope.launch {
                        TimeSync.calibrate(this@MainActivity, Prefs.timeServer(this@MainActivity))
                        settingsTimeRefresh?.invoke()
                    }
                }
                lastSyncRequestedAt = syncReq
            }
        }
        // ホログラム表示が他端末で始まったら、この端末も表示する（アプリを開いている間だけ）
        val hDoc = Repo.holoDoc(uid)
        holoReg?.remove()
        holoReg = hDoc?.addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) return@addSnapshotListener
            val active = snap.getBoolean("active") == true
            if (active && mainResumed && !HoloActivity.isOpen) {
                startActivity(Intent(this, HoloActivity::class.java))
            }
        }
        // 起動時にも一度補正しておく
        lifecycleScope.launch { TimeSync.calibrate(this@MainActivity, Prefs.timeServer(this@MainActivity)) }
        handler.removeCallbacks(heartbeat)
        handler.post(heartbeat)
        SyncWorker.enqueueOneTime(this)
    }

    private fun stopMainListeners() {
        alarmsReg?.remove(); alarmsReg = null
        timersReg?.remove(); timersReg = null
        locsReg?.remove(); locsReg = null
        stateReg?.remove(); stateReg = null
        settingsReg?.remove(); settingsReg = null
        holoReg?.remove(); holoReg = null
        handler.removeCallbacks(heartbeat)
    }

    /**
     * 位置アラームは検知した端末だけでなく全端末で鳴らす（振動のみ）。
     * 検知端末が state/current に ringing=true・ringKind=loc を書くので、
     * それを見たこの端末も RingService を開始する。停止はどの端末からでも
     * state 経由で全端末に伝わる（RingService の監視）。
     */
    private fun handleLocRingState() {
        val st = stateMap ?: return
        if (st["ringing"] != true || st["ringKind"] != "loc") return
        val key = (st["alarmId"] as? String ?: "") + "@" + ((st["startedAtMs"] as? Number)?.toLong() ?: 0L)
        if (key == handledLocRingKey || RingService.isRinging) return
        handledLocRingKey = key
        val i = Intent(this, RingService::class.java).apply {
            action = RingService.ACTION_RING
            putExtra(RingService.EXTRA_ALARM_ID, st["alarmId"] as? String)
            putExtra(RingService.EXTRA_LABEL, st["label"] as? String ?: "位置アラーム")
            putExtra(RingService.EXTRA_TIME, st["timeText"] as? String ?: "")
            putExtra(RingService.EXTRA_KIND, "loc")
            putExtra(RingService.EXTRA_FROM_STATE, true)
        }
        try { ContextCompat.startForegroundService(this, i) } catch (e: Exception) { }
    }

    /** PWA/他端末からのテスト鳴動：アプリを開いている間だけ追随する（PWA版と同じ制約）。 */
    private fun handleTestState() {
        val test = stateMap?.get("test") as? Map<*, *> ?: run { testRingActive = false; return }
        val until = (test["until"] as? Number)?.toLong() ?: 0
        if (until > TimeSync.now(this) && !RingService.isRinging && !testRingActive) {
            testRingActive = true
            val i = Intent(this, RingService::class.java).apply {
                action = RingService.ACTION_RING
                putExtra(RingService.EXTRA_KIND, "test")
                putExtra(RingService.EXTRA_LABEL, "テスト鳴動")
                putExtra(RingService.EXTRA_TIME, SimpleDateFormat("HH:mm", Locale.JAPAN).format(Date()))
            }
            ContextCompat.startForegroundService(this, i)
            handler.postDelayed({ testRingActive = false }, 16000)
        }
    }

    private var lastPrepKey = ""
    private var lastPrepStage = 0

    /** 鳴動前の自動準備（アプリを開いている間）：鳴動が近づいたら時刻同期と曲の読み込みを行う。 */
    private fun ringPrepCheck(now: Long) {
        var next: Long? = null
        var key = ""
        for (a in alarms) {
            if (!a.enabled) continue
            val t = a.nextFire(now) ?: continue
            if (next == null || t < next!!) { next = t; key = "a:" + a.id + "@" + t }
        }
        for (t in timers) {
            if (t.endsAtMs > now && (next == null || t.endsAtMs < next!!)) { next = t.endsAtMs; key = "t:" + t.id + "@" + t.endsAtMs }
        }
        val su = (stateMap?.get("snoozeUntil") as? Number)?.toLong()
        if (su != null && su > now && (next == null || su < next!!)) { next = su; key = "s@" + su }
        val n = next
        if (n == null) { lastPrepKey = ""; lastPrepStage = 0; return }
        if (key != lastPrepKey) { lastPrepKey = key; lastPrepStage = 0 }
        val until = n - now
        if (until <= 150_000 && lastPrepStage < 1) {
            lastPrepStage = 1
            lifecycleScope.launch { RingPrep.run(this@MainActivity) }
        }
        if (until <= 25_000 && lastPrepStage < 2) {
            lastPrepStage = 2
            lifecycleScope.launch { TimeSync.calibrate(this@MainActivity, Prefs.timeServer(this@MainActivity)) }
        }
    }

    private fun tickClock() {
        if (binding.mainLayout.visibility != View.VISIBLE) return
        val now = TimeSync.now(this)
        // タイマーの残り時間を更新する
        for (t in timers) {
            timerRemainViews[t.id]?.text = when {
                t.endsAtMs > 0 -> hmsText(t.endsAtMs - now)
                t.pausedMs > 0 -> hmsText(t.pausedMs)
                else -> hmsText(t.durationMs)
            }
            // 鳴動が終わったタイマーは、設定時間に巻き戻して開始待ちに戻す（再使用しやすくするため）。
            // 鳴動中・スヌーズ待ちのものは対象外。停止処理の取りこぼしがあってもここで必ず巻き戻る
            if (t.endsAtMs in 1..now) {
                val ringingThis = (stateMap?.get("ringing") as? Boolean) == true && stateMap?.get("alarmId") == t.id
                val snoozeThis = ((stateMap?.get("snoozeUntil") as? Number)?.toLong() ?: 0L) > now && stateMap?.get("alarmId") == t.id
                if (!ringingThis && !snoozeThis && rewindSent.add(t.id + "@" + t.endsAtMs)) {
                    val uid = Repo.uid()
                    if (uid != null) {
                        Repo.timersCol(uid)?.document(t.id)?.update(mapOf("endsAtMs" to 0L, "pausedMs" to 0L))
                    }
                }
            }
        }
        ringPrepCheck(now)
        binding.clockText.text = SimpleDateFormat("HH:mm:ss", Locale.JAPAN).format(Date(now))
        binding.dateText.text = SimpleDateFormat("M月d日（E）", Locale.JAPAN).format(Date(now))
        val snoozeUntil = (stateMap?.get("snoozeUntil") as? Number)?.toLong()
        if (snoozeUntil != null && snoozeUntil > now) {
            binding.nextText.text = "スヌーズ中… ${SimpleDateFormat("HH:mm", Locale.JAPAN).format(Date(snoozeUntil))} に再び鳴ります"
            return
        }
        var best: Long? = null
        var bestAlarm: AlarmItem? = null
        for (a in alarms) {
            if (!a.enabled) continue
            val t = a.nextFire(now) ?: continue
            if (best == null || t < best!!) { best = t; bestAlarm = a }
        }
        if (best != null) {
            val diff = best!! - now
            val hh = diff / 3600000
            val mm = diff % 3600000 / 60000
            val ss = diff % 60000 / 1000
            val labelPart = bestAlarm?.label?.takeIf { it.isNotEmpty() }?.let { "「$it」" } ?: ""
            binding.nextText.text = "次のアラーム ${SimpleDateFormat("HH:mm", Locale.JAPAN).format(Date(best!!))}（あと ${if (hh > 0) "${hh}時間" else ""}${mm}分${ss}秒）$labelPart"
        } else {
            binding.nextText.text = "次のアラームはありません"
        }
    }

    private fun renderStateMsg() {
        val s = stateMap
        val text = when {
            s == null -> ""
            s["ringing"] == true -> "🔔 鳴動中です" + ((s["startedBy"] as? String)?.let { "（$it）" } ?: "")
            ((s["snoozeUntil"] as? Number)?.toLong() ?: 0) > TimeSync.now(this) ->
                "💤 スヌーズ中（${s["snoozedBy"] as? String ?: ""}）"
            s["stoppedBy"] != null -> "✅ 前回のアラームは ${s["stoppedBy"]} が止めました"
            else -> ""
        }
        binding.stateMsgText.text = text
        binding.stateMsgText.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun renderAlarms() {
        val container = binding.alarmsContainer
        container.removeAllViews()
        if (alarms.isEmpty()) {
            val tv = TextView(this).apply {
                text = "アラームはまだありません。「＋ アラームを追加」から追加してください。"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
                textSize = 12.5f
            }
            container.addView(tv)
            return
        }
        val list = if (Prefs.secFold(this, "a") == 1) alarms.filter { it.enabled } else alarms
        if (list.isEmpty()) {
            val tv = TextView(this).apply {
                text = Lang.s(this@MainActivity, "有効なアラームはありません。")
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
                textSize = 12.5f
            }
            container.addView(tv)
            return
        }
        for (a in list) {
            val row = ItemAlarmBinding.inflate(LayoutInflater.from(this), container, false)
            row.timeText.text = a.time
            row.labelText.text = a.label.ifEmpty { Lang.s(this, "（ラベルなし）") }
            val dn = Lang.dayNames(this)
            val dset = a.days.distinct().sorted()
            row.daysText.text = if (dset.size == 7) Lang.s(this, "毎日")
            else if (dset == listOf(1, 2, 3, 4, 5)) Lang.s(this, "平日")
            else if (a.days.isNotEmpty())
                a.days.sorted().joinToString(" ") { dn[it] } + " " + Lang.s(this, "くり返し")
            else if (a.isFinished) Lang.s(this, "一回のみ（終了）")
            else Lang.s(this, "一回のみ")
            // 行の表記は「時:分 ラベル オンオフスイッチ 編集」（削除は編集画面の中）
            row.enabledSwitch.setOnCheckedChangeListener(null)
            row.enabledSwitch.isChecked = a.enabled
            row.enabledSwitch.setOnCheckedChangeListener { _, checked ->
                val uid = Repo.uid() ?: return@setOnCheckedChangeListener
                if (!checked) {
                    Repo.alarmsCol(uid)?.document(a.id)?.update("enabled", false)
                } else {
                    // 再び有効にしたら「終了」印も外す
                    Repo.alarmsCol(uid)?.document(a.id)
                        ?.update(mapOf("enabled" to true, "finishedAt" to FieldValue.delete()))
                    // オンにした直後は有効のみ表示にする
                    Prefs.setSecFold(this, "a", 1)
                    applySecVisibility()
                    renderAlarms()
                }
            }
            row.editBtn.text = Lang.s(this, "編集")
            row.editBtn.setOnClickListener { showAlarmDialog(a) }
            container.addView(row.root)
        }
    }

    /** アラーム追加/編集ダイアログ（PWA版モーダルと同項目：時刻・ラベル・繰り返し）。 */
    /** タイマー行の表記：時:分:秒（H:MM:SS）にする。 */
    private fun hmsText(ms: Long): String {
        val s = maxOf(0L, (ms + 999) / 1000)
        return "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60)
    }

    private fun renderTimers() {
        val container = binding.timersContainer
        container.removeAllViews()
        timerRemainViews.clear()
        if (timers.isEmpty()) {
            val tv = TextView(this).apply {
                text = "タイマーはありません。「＋ タイマーを追加」からセットできます。"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
                textSize = 12.5f
            }
            container.addView(tv)
            return
        }
        val list = if (Prefs.secFold(this, "t") == 1) timers.filter { it.endsAtMs > 0 || it.pausedMs > 0 } else timers
        if (list.isEmpty()) {
            val tv = TextView(this).apply {
                text = Lang.s(this@MainActivity, "開始中のタイマーはありません。")
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
                textSize = 12.5f
            }
            container.addView(tv)
            return
        }
        for (t in list) {
            val row = ItemTimerBinding.inflate(LayoutInflater.from(this), container, false)
            val paused = t.endsAtMs <= 0 && t.pausedMs > 0 // 一時停止中（残り時間を保持）
            val standby = t.endsAtMs <= 0 && !paused // endsAtMs=0 は「開始待ち」（開始ボタンでスタート）
            // 行の表記は時:分:秒：開始待ちは「H:MM:SS 開始 編集 削除」、実行中は「H:MM:SS 一時停止 編集 削除」、一時停止中は「H:MM:SS 再開 編集 削除」
            row.remainText.text = when {
                standby -> hmsText(t.durationMs)
                paused -> hmsText(t.pausedMs)
                else -> hmsText(t.endsAtMs - TimeSync.now(this))
            }
            timerRemainViews[t.id] = row.remainText
            row.labelText.text = t.label
            row.startBtn.text = Lang.s(this, "開始")
            row.stopBtn.text = Lang.s(this, "一時停止")
            row.resumeBtn.text = Lang.s(this, "再開")
            row.editBtn.text = Lang.s(this, "編集")
            if (standby) {
                row.startBtn.visibility = View.VISIBLE
                row.startBtn.setOnClickListener {
                    val uid = Repo.uid() ?: return@setOnClickListener
                    Repo.timersCol(uid)?.document(t.id)?.update(
                        mapOf(
                            "endsAtMs" to TimeSync.now(this) + t.durationMs,
                            "pausedMs" to 0L,
                            "startedBy" to Prefs.deviceName(this)
                        )
                    )
                    // 開始した直後は開始中のみ表示にする
                    Prefs.setSecFold(this, "t", 1)
                    applySecVisibility()
                    renderTimers()
                }
            } else if (paused) {
                row.resumeBtn.visibility = View.VISIBLE
                row.resumeBtn.setOnClickListener {
                    val uid = Repo.uid() ?: return@setOnClickListener
                    Repo.timersCol(uid)?.document(t.id)?.update(
                        mapOf(
                            "endsAtMs" to TimeSync.now(this) + t.pausedMs,
                            "pausedMs" to 0L,
                            "startedBy" to Prefs.deviceName(this)
                        )
                    )
                }
            } else {
                row.stopBtn.visibility = View.VISIBLE
                row.stopBtn.setOnClickListener {
                    val uid = Repo.uid() ?: return@setOnClickListener
                    Repo.timersCol(uid)?.document(t.id)?.update(
                        mapOf(
                            "endsAtMs" to 0L,
                            "pausedMs" to (t.endsAtMs - TimeSync.now(this)).coerceAtLeast(0L)
                        )
                    )
                }
            }
            row.editBtn.setOnClickListener { showTimerDialog(t) }
            container.addView(row.root)
        }
    }


    private fun renderLocs() {
        val container = binding.locsContainer
        container.removeAllViews()
        if (locs.isEmpty()) {
            val tv = TextView(this).apply {
                text = Lang.s(this@MainActivity, "位置アラームはありません。")
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
                textSize = 12.5f
            }
            container.addView(tv)
            return
        }
        val list = if (Prefs.secFold(this, "l") == 1) locs.filter { it.enabled } else locs
        if (list.isEmpty()) {
            val tv = TextView(this).apply {
                text = Lang.s(this@MainActivity, "有効な位置アラームはありません。")
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
                textSize = 12.5f
            }
            container.addView(tv)
            return
        }
        for (a in list) {
            val row = com.pluteus.syncalarm.databinding.ItemAlarmBinding.inflate(
                LayoutInflater.from(this), container, false
            )
            row.timeText.text = "📍"
            row.timeText.textSize = 24f
            row.labelText.text = a.label
            row.daysText.text = Lang.s(this, "半径") + a.radiusM + "m" +
                if (!a.enabled && a.finished) Lang.s(this, "（終了）") else ""
            row.editBtn.text = Lang.s(this, "編集")
            row.enabledSwitch.isChecked = a.enabled
            row.enabledSwitch.setOnCheckedChangeListener { _, checked ->
                val uid = Repo.uid() ?: return@setOnCheckedChangeListener
                if (!checked) {
                    Repo.locCol(uid)?.document(a.id)?.update("enabled", false)
                } else {
                    ensureLocationPermission()
                    Repo.locCol(uid)?.document(a.id)?.update(
                        mapOf(
                            "enabled" to true,
                            "finishedAt" to com.google.firebase.firestore.FieldValue.delete()
                        )
                    )
                    Prefs.setSecFold(this, "l", 1)
                    applySecVisibility()
                    renderLocs()
                }
            }
            row.editBtn.setOnClickListener { showLocDialog(a) }
            container.addView(row.root)
        }
    }

    private fun ensureLocationPermission() {
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION), 4712)
        }
    }

    private fun showLocDialog(existing: LocAlarmItem?) {
        val uid = Repo.uid() ?: return
        val dlg = com.pluteus.syncalarm.databinding.DialogLocBinding.inflate(LayoutInflater.from(this))
        var pickedName = existing?.label ?: ""
        var pickedLat = existing?.lat
        var pickedLng = existing?.lng
        if (existing != null) {
            dlg.locRadius.setText(existing.radiusM.toString())
            dlg.locLabel.setText(existing.label)
            dlg.locPicked.text = "📍 " + existing.label +
                "（" + "%.5f".format(existing.lat) + ", " + "%.5f".format(existing.lng) + "）"
            dlg.locDeleteBtn.visibility = View.VISIBLE
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(Lang.s(this, if (existing != null) "位置アラームを編集" else "位置アラームを追加"))
            .setView(dlg.root)
            .create()
        dlg.locSearchBtn.setOnClickListener {
            val q = dlg.locSearchInput.text.toString().trim()
            if (q.isEmpty()) return@setOnClickListener
            dlg.locResults.removeAllViews()
            val searching = TextView(this).apply { text = Lang.s(this@MainActivity, "検索中…") }
            dlg.locResults.addView(searching)
            Thread {
                val results = mutableListOf<Triple<String, Double, Double>>()
                var displayNames = listOf<String>()
                try {
                    val url = java.net.URL(
                        "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=8" +
                            "&accept-language=ja&countrycodes=jp&q=" +
                            java.net.URLEncoder.encode(q, "UTF-8")
                    )
                    val conn = url.openConnection() as java.net.HttpURLConnection
                    conn.setRequestProperty("User-Agent", "sync-alarm-android")
                    conn.connectTimeout = 10000
                    conn.readTimeout = 10000
                    val body = conn.inputStream.bufferedReader().readText()
                    val arr = org.json.JSONArray(body)
                    val names = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val name = o.optString("name").ifEmpty {
                            o.optString("display_name").split(",")[0].trim()
                        }
                        results.add(Triple(name, o.optDouble("lat"), o.optDouble("lon")))
                        names.add(o.optString("display_name"))
                    }
                    displayNames = names
                } catch (_: Exception) { }
                runOnUiThread {
                    dlg.locResults.removeAllViews()
                    if (results.isEmpty()) {
                        val tv = TextView(this).apply {
                            text = Lang.s(this@MainActivity, "見つかりませんでした。")
                        }
                        dlg.locResults.addView(tv)
                    }
                    results.forEachIndexed { idx, r ->
                        val b = android.widget.Button(this).apply {
                            text = "📍 " + displayNames[idx]
                            gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                        }
                        b.setOnClickListener {
                            pickedName = r.first
                            pickedLat = r.second
                            pickedLng = r.third
                            dlg.locPicked.text = "📍 " + displayNames[idx] +
                                "（" + "%.5f".format(r.second) + ", " + "%.5f".format(r.third) + "）"
                            // ラベルはランドマーク名がデフォルト
                            if (dlg.locLabel.text.toString().trim().isEmpty()) {
                                dlg.locLabel.setText(r.first)
                            }
                            dlg.locResults.removeAllViews()
                        }
                        dlg.locResults.addView(b)
                    }
                }
            }.start()
        }
        dlg.locDeleteBtn.setOnClickListener {
            if (existing != null) Repo.locCol(uid)?.document(existing.id)?.delete()
            dialog.dismiss()
        }
        dlg.locCancelBtn.setOnClickListener { dialog.dismiss() }
        dlg.locSaveBtn.setOnClickListener {
            val lat = pickedLat
            val lng = pickedLng
            if (lat == null || lng == null) {
                Toast.makeText(this, Lang.s(this, "検索して場所を選んでください"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ensureLocationPermission()
            val radiusM = (dlg.locRadius.text.toString().toLongOrNull() ?: 500L).coerceIn(10L, 100000L)
            val label = dlg.locLabel.text.toString().trim().ifEmpty { pickedName }
            val data = mapOf<String, Any>(
                "label" to label,
                "lat" to lat,
                "lng" to lng,
                "radiusM" to radiusM,
                "enabled" to true // 保存すると自動でオン
            )
            if (existing != null) {
                val m = HashMap<String, Any?>(data)
                m["finishedAt"] = com.google.firebase.firestore.FieldValue.delete()
                Repo.locCol(uid)?.document(existing.id)?.update(m)
            } else {
                val m = HashMap<String, Any?>(data)
                m["createdBy"] = Prefs.deviceName(this)
                m["createdAt"] = FieldValue.serverTimestamp()
                Repo.locCol(uid)?.add(m)
            }
            Prefs.setSecFold(this, "l", 1)
            applySecVisibility()
            dialog.dismiss()
        }
        dialog.show()
    }

    private fun showTimerDialog(existing: TimerItem? = null) {
        val uid = Repo.uid() ?: return
        val dlg = DialogTimerBinding.inflate(LayoutInflater.from(this))
        dlg.hoursPicker.minValue = 0
        dlg.hoursPicker.maxValue = 99
        dlg.minutesPicker.minValue = 0
        dlg.minutesPicker.maxValue = 59
        if (existing != null) {
            // 編集時はそのタイマーの設定時間とラベルを引き継ぐ。開始中・一時停止中は現在の残り時間をデフォルトにする（分単位に切り上げ）
            var totalMs = existing.durationMs
            val now = TimeSync.now(this)
            if (existing.endsAtMs > now) totalMs = (existing.endsAtMs - now + 59999) / 60000 * 60000
            else if (existing.pausedMs > 0) totalMs = (existing.pausedMs + 59999) / 60000 * 60000
            dlg.hoursPicker.value = (totalMs / 3600000).toInt()
            dlg.minutesPicker.value = (totalMs % 3600000 / 60000).toInt()
            dlg.labelInput.setText(existing.label)
        } else {
            // 追加時のデフォルトは前回設定した時間（全端末で共有）
            dlg.hoursPicker.value = Prefs.lastTimerHours(this)
            dlg.minutesPicker.value = Prefs.lastTimerMinutes(this)
        }
        // スピナーと4桁入力を相互に同期する（アラームの時刻入力と同じ方式）
        var guard = false
        fun syncDigits() {
            guard = true
            dlg.digitsInput.setText("%02d%02d".format(dlg.hoursPicker.value, dlg.minutesPicker.value))
            guard = false
        }
        syncDigits()
        val pickerListener = android.widget.NumberPicker.OnValueChangeListener { _, _, _ ->
            if (!guard) syncDigits()
        }
        dlg.hoursPicker.setOnValueChangedListener(pickerListener)
        dlg.minutesPicker.setOnValueChangedListener(pickerListener)
        dlg.digitsInput.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                if (guard) return
                val t = s?.toString()?.filter { it.isDigit() } ?: ""
                if (t.length == 4) {
                    val h = t.substring(0, 2).toInt()
                    val m = t.substring(2, 4).toInt()
                    if (m <= 59) {
                        guard = true
                        dlg.hoursPicker.value = h
                        dlg.minutesPicker.value = m
                        guard = false
                    }
                }
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) { }
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { }
        })
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing != null) "タイマーを編集" else "タイマーを追加")
            .setView(dlg.root)
            .create()
        // 下端ボタン：🗑️（削除）、キャンセル、💾（保存）、💾▶️（保存してスタート）
        dlg.timerCancelBtn.text = Lang.s(this, "キャンセル")
        if (existing != null) {
            dlg.timerDeleteBtn.visibility = android.view.View.VISIBLE
            dlg.timerDeleteBtn.setOnClickListener {
                Repo.timersCol(uid)?.document(existing.id)?.delete()
                dialog.dismiss()
            }
        }
        dlg.timerCancelBtn.setOnClickListener { dialog.dismiss() }
        fun saveTimer(startNow: Boolean) {
                val h = dlg.hoursPicker.value
                val m = dlg.minutesPicker.value
                val total = h * 3600000L + m * 60000L
                if (total <= 0L) {
                    Toast.makeText(this, "時間と分を入れてください", Toast.LENGTH_SHORT).show()
                    return
                }
                val label = dlg.labelInput.text.toString().trim()
                // 今回の時間を「前回の設定」として覚える（次回のデフォルトになる。全端末で共有）
                Prefs.setLastTimer(this@MainActivity, h, m)
                lifecycleScope.launch { Repo.writeLastTimer(uid, h, m) }
                // 💾保存＝開始待ち、💾▶️保存してスタート＝そのままカウントダウン開始
                val endsAt = if (startNow) TimeSync.now(this@MainActivity) + total else 0L
                if (existing != null) {
                    Repo.timersCol(uid)?.document(existing.id)?.update(
                        mapOf(
                            "label" to label,
                            "hours" to h,
                            "minutes" to m,
                            "durationMs" to total,
                            "endsAtMs" to endsAt,
                            "pausedMs" to 0L
                        )
                    )
                } else {
                    Repo.timersCol(uid)?.add(
                        mapOf(
                            "label" to label,
                            "hours" to h,
                            "minutes" to m,
                            "durationMs" to total,
                            "endsAtMs" to endsAt,
                            "pausedMs" to 0L,
                            "startedBy" to Prefs.deviceName(this),
                            "createdBy" to Prefs.deviceName(this),
                            "createdAt" to FieldValue.serverTimestamp()
                        )
                    )
                }
                if (startNow) {
                    Prefs.setSecFold(this@MainActivity, "t", 1) // 開始直後は開始中のみ表示
                    applySecVisibility()
                }
                dialog.dismiss()
        }
        dlg.timerSaveBtn.setOnClickListener { saveTimer(false) }
        dlg.timerSaveStartBtn.setOnClickListener { saveTimer(true) }
        dialog.show()
    }

    private fun showAlarmDialog(existing: AlarmItem?) {
        val uid = Repo.uid() ?: return
        val dlg = DialogAlarmBinding.inflate(LayoutInflater.from(this))
        val dayBoxes: List<Pair<CheckBox, Int>> = listOf(
            dlg.cbMon to 1, dlg.cbTue to 2, dlg.cbWed to 3, dlg.cbThu to 4,
            dlg.cbFri to 5, dlg.cbSat to 6, dlg.cbSun to 0
        )
        if (existing != null) {
            val (h, m) = existing.time.split(":").let { (it.getOrNull(0)?.toIntOrNull() ?: 7) to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
            dlg.timePicker.hour = h
            dlg.timePicker.minute = m
            dlg.labelInput.setText(existing.label)
            dayBoxes.forEach { (box, v) -> box.isChecked = existing.days.contains(v) }
        } else {
            // 追加時のデフォルト時刻は現在時刻（補正済み）
            val cal = java.util.Calendar.getInstance().apply { timeInMillis = TimeSync.now(this@MainActivity) }
            dlg.timePicker.hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
            dlg.timePicker.minute = cal.get(java.util.Calendar.MINUTE)
        }
        // 24時間制4桁入力とドラム（スピナー）を相互に同期する
        var digitsGuard = false
        fun syncDigitsFromPicker() {
            digitsGuard = true
            dlg.digitsInput.setText("%02d%02d".format(dlg.timePicker.hour, dlg.timePicker.minute))
            digitsGuard = false
        }
        syncDigitsFromPicker()
        dlg.timePicker.setOnTimeChangedListener { _, _, _ ->
            if (!digitsGuard) syncDigitsFromPicker()
        }
        dlg.digitsInput.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                if (digitsGuard) return
                val t = s?.toString()?.filter { it.isDigit() } ?: ""
                if (t.length == 4) {
                    val h = t.substring(0, 2).toInt()
                    val m = t.substring(2, 4).toInt()
                    if (h <= 23 && m <= 59) {
                        digitsGuard = true
                        dlg.timePicker.hour = h
                        dlg.timePicker.minute = m
                        digitsGuard = false
                    }
                }
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) { }
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { }
        })
        AlertDialog.Builder(this)
            .setTitle(if (existing != null) "アラームを編集" else "アラームを追加")
            .setView(dlg.root)
            .setPositiveButton(if (existing != null) "保存する" else "追加する") { _, _ ->
                val time = "%02d:%02d".format(dlg.timePicker.hour, dlg.timePicker.minute)
                val label = dlg.labelInput.text.toString().trim()
                val days = dayBoxes.filter { it.first.isChecked }.map { it.second }
                val col = Repo.alarmsCol(uid) ?: return@setPositiveButton
                if (existing != null) {
                    // 編集したら必ず有効化する（終了したアラームの再使用もこの経路。「終了」印も外す）
                    col.document(existing.id).update(mapOf("time" to time, "label" to label, "days" to days, "enabled" to true, "finishedAt" to FieldValue.delete()))
                } else {
                    col.add(
                        mapOf(
                            "time" to time, "label" to label, "days" to days,
                            "enabled" to true, "createdAt" to FieldValue.serverTimestamp()
                        )
                    )
                }
            }
            .setNegativeButton("キャンセル", null)
            .apply {
                // 削除は編集画面の中に置く
                if (existing != null) setNeutralButton("削除") { _, _ ->
                    Repo.alarmsCol(uid)?.document(existing.id)?.delete()
                }
            }
            .show()
    }

    /** 設定ダイアログ（PWA版の設定モーダルと同項目＋Android固有の権限案内）。 */
    /** メイン画面のセクション表示/非表示（見出しタップで切り替え、状態は端末内に記憶）。 */
    private fun applySecVisibility() {
        val fa = Prefs.secFold(this, "a")
        val ft = Prefs.secFold(this, "t")
        val fl = Prefs.secFold(this, "l")
        binding.alarmsContainer.visibility = if (fa == 2) View.GONE else View.VISIBLE
        binding.timersContainer.visibility = if (ft == 2) View.GONE else View.VISIBLE
        binding.locsContainer.visibility = if (fl == 2) View.GONE else View.VISIBLE
        binding.alarmSecHead.text = Lang.s(this, "アラーム") + when (fa) {
            2 -> " ▸"; 1 -> " ▾ " + Lang.s(this, "有効のみ"); else -> " ▾"
        }
        binding.timerSecHead.text = Lang.s(this, "タイマー") + when (ft) {
            2 -> " ▸"; 1 -> " ▾ " + Lang.s(this, "開始中のみ"); else -> " ▾"
        }
        binding.locSecHead.text = Lang.s(this, "位置アラーム") + when (fl) {
            2 -> " ▸"; 1 -> " ▾ " + Lang.s(this, "有効のみ"); else -> " ▾"
        }
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** オフライン時は共有メモ／共有キーボードのボタンを灰色にする（開けない）。 */
    private fun applyOnlineState() {
        val off = !isOnline()
        binding.memoBtn.alpha = if (off) 0.35f else 1f
        binding.kbdBtn.alpha = if (off) 0.35f else 1f
    }

    private fun toggleSec(key: String) {
        Prefs.setSecFold(this, key, (Prefs.secFold(this, key) + 1) % 3)
        applySecVisibility()
        renderAlarms()
        renderTimers()
        renderLocs()
    }

    /** 表示言語をメイン画面の文言へ反映する（設定の言語タブから呼ばれる）。 */
    fun applyLanguage() {
        binding.testBtn.text = Lang.s(this, if (Prefs.soundEnabled(this)) "テスト鳴動（15秒・全端末）" else "テスト振動（15秒・全端末）")
        binding.addBtn.text = Lang.s(this, "＋ アラームを追加")
        binding.addTimerBtn.text = Lang.s(this, "＋ タイマーを追加")
        binding.addLocBtn.text = Lang.s(this, "＋ 位置アラームを追加")
        applySecVisibility()
        renderAlarms()
        renderTimers()
        renderLocs()
    }

    /** 設定ダイアログの静的文言へ表示言語を反映する。 */
    private fun applyDialogLang(dlg: DialogSettingsBinding) {
        dlg.tabStdBtn.text = Lang.s(this, "標準")
        dlg.tabPermBtn.text = if (Prefs.lang(this) == "en") "Permissions" else "許可"
        dlg.tabDevBtn.text = if (Prefs.lang(this) == "en") "Devices" else "端末"
        dlg.tabLangBtn.text = if (Prefs.lang(this) == "en") "UI" else "UI設定"
        dlg.tabUpdBtn.text = Lang.s(this, "更新")
        dlg.updCheckBtn.text = Lang.s(this, "更新を確認")
        dlg.updInstallBtn.text = Lang.s(this, "インストール")
        dlg.updVersionLabel.text = Lang.s(this, "現在のバージョン") + "：" + UpdateChecker.currentVersion(this)
        dlg.themeLabel.text = Lang.s(this, "テーマ")
        dlg.themeDarkBtn.text = Lang.s(this, "ダーク")
        dlg.themeLightBtn.text = Lang.s(this, "ライト")
        dlg.accountHead.text = Lang.s(this, "アカウント・Firebase")
        dlg.logoutBtn.text = Lang.s(this, "ログアウト")
        dlg.devNameLabel.text = Lang.s(this, "この端末の名前")
        dlg.saveDeviceBtn.text = Lang.s(this, "保存")
        dlg.soundHead.text = Lang.s(this, "鳴動")
        dlg.localFileBtn.text = if (Prefs.lang(this) == "en") "📁 Choose a music file on this device" else "📁 端末内の音楽ファイルを指定"
        dlg.syncTimeBtn.text = if (Prefs.lang(this) == "en") "Sync time (all devices)" else "時刻を同期（全端末）"
        dlg.batteryBtn.text = if (Prefs.lang(this) == "en") "Exclude from battery optimization" else "電池の最適化から除外する"
        dlg.autostartBtn.text = if (Prefs.lang(this) == "en") "Autostart / background permission (maker settings)" else "自動起動・バックグラウンド許可（メーカー設定）"
        val en = Prefs.lang(this) == "en"
        dlg.tabHoloBtn.text = if (en) "Holo" else "ホロ"
        dlg.holoFlipLabel.text = if (en) "Vertical flip for pyramid (synced)" else "頭足反転（ピラミッド投影用・全端末で同期）"
        dlg.holoPosLabel.text = if (en) "This device's position" else "端末の平面配置位置（この端末のみ）"
        dlg.holoPosFrontBtn.text = if (en) "Front" else "正面"
        dlg.holoPosBackBtn.text = if (en) "Back" else "背面"
        dlg.holoPosRightBtn.text = if (en) "Right" else "右側"
        dlg.holoPosLeftBtn.text = if (en) "Left" else "左側"
        dlg.holoPosTopBtn.text = if (en) "Top" else "頭上"
        dlg.holoModelLabel.text = if (en) "🧍 VRM model (synced)" else "🧍 VRMモデル（全端末で同期）"
        dlg.holoModelPickBtn.text = if (en) "Choose from thumbnails" else "サムネイルから選ぶ"
    }

    /** VRMモデルをサムネイル一覧から選ぶ（VRMちゃんと！と同じ同名 .png サムネイル）。 */
    private fun showVrmThumbPicker(current: String, onPicked: (String) -> Unit) {
        val en = Prefs.lang(this) == "en"
        Toast.makeText(this, if (en) "Loading model list…" else "モデル一覧を読み込み中…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val entries = VrmList.fetch(this@MainActivity)
            val cellPx = (resources.displayMetrics.widthPixels * 0.26).toInt()
            val grid = GridLayout(this@MainActivity).apply {
                columnCount = 3
                setPadding(24, 16, 24, 16)
            }
            val scroll = ScrollView(this@MainActivity).apply { addView(grid) }
            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle(if (en) "🧍 Choose a VRM model" else "🧍 VRMモデルを選ぶ")
                .setView(scroll)
                .setNegativeButton(Lang.s(this@MainActivity, "キャンセル"), null)
                .create()
            fun cell(value: String, label: String, modelFile: String?) {
                val col = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(8, 8, 8, 8)
                    layoutParams = GridLayout.LayoutParams().apply { width = cellPx + 16 }
                }
                val img = ImageView(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(cellPx, cellPx)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.panel2))
                }
                val fb = TextView(this@MainActivity).apply {
                    text = label
                    textSize = 10f
                    gravity = Gravity.CENTER
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
                    layoutParams = LinearLayout.LayoutParams(cellPx, cellPx)
                    setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.panel2))
                    visibility = View.GONE
                }
                val name = TextView(this@MainActivity).apply {
                    text = (if (value == current) "▶ " else "") + label
                    textSize = 10.5f
                    gravity = Gravity.CENTER
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
                }
                if (modelFile != null) {
                    col.addView(img)
                    col.addView(fb)
                    lifecycleScope.launch {
                        val f = withContext(Dispatchers.IO) { HoloCache.downloadThumb(this@MainActivity, modelFile) }
                        val bmp = if (f != null) withContext(Dispatchers.IO) {
                            try { BitmapFactory.decodeFile(f.absolutePath) } catch (e: Exception) { null }
                        } else null
                        if (bmp != null) img.setImageBitmap(bmp) else { img.visibility = View.GONE; fb.visibility = View.VISIBLE }
                    }
                } else {
                    fb.visibility = View.VISIBLE
                    col.addView(fb)
                }
                col.addView(name)
                col.setOnClickListener {
                    onPicked(value)
                    dialog.dismiss()
                }
                grid.addView(col)
            }
            cell("", if (en) "(Not selected: AliciaSolid.vrm)" else "（未選択：AliciaSolid.vrm）", null)
            for (e in entries) cell(e, e, e)
            if (entries.isEmpty()) {
                Toast.makeText(this@MainActivity, if (en) "Could not load the model list" else "モデル一覧を取得できませんでした", Toast.LENGTH_LONG).show()
            }
            dialog.show()
        }
    }

    private fun showSettingsDialog() {
        val dlg = DialogSettingsBinding.inflate(LayoutInflater.from(this))
        // タブ切り替え（標準／確実に鳴らすための許可／接続中の端末／表示言語設定）
        val tabBtns = listOf(dlg.tabStdBtn, dlg.tabPermBtn, dlg.tabDevBtn, dlg.tabLangBtn, dlg.tabHoloBtn, dlg.tabUpdBtn)
        val tabSecs = listOf(dlg.secStd, dlg.secPerm, dlg.secDev, dlg.secLang, dlg.secHolo, dlg.secUpd)
        fun selectTab(i: Int) {
            tabSecs.forEachIndexed { j, sec -> sec.visibility = if (i == j) View.VISIBLE else View.GONE }
            tabBtns.forEachIndexed { j, btn -> btn.alpha = if (i == j) 1f else 0.55f }
        }
        tabBtns.forEachIndexed { i, btn -> btn.setOnClickListener { selectTab(i) } }
        selectTab(0)
        // 更新タブ：現在のバージョン＋Google Driveへの更新確認とインストール
        dlg.updVersionLabel.text = Lang.s(this, "現在のバージョン") + "：" + UpdateChecker.currentVersion(this)
        var updApkId: String? = null
        dlg.updCheckBtn.setOnClickListener {
            dlg.updStatus.text = Lang.s(this, "確認中…")
            dlg.updInstallBtn.visibility = View.GONE
            updApkId = null
            lifecycleScope.launch {
                when (val r = UpdateChecker.checkManual(this@MainActivity)) {
                    is UpdateChecker.ManualResult.Available -> {
                        updApkId = r.id
                        dlg.updStatus.text = Lang.s(this@MainActivity, "新しいバージョンがあります。") +
                            if (r.modifiedText.isNotEmpty()) "（app-debug.apk: " + r.modifiedText + "）" else ""
                        dlg.updInstallBtn.visibility = View.VISIBLE
                    }
                    is UpdateChecker.ManualResult.UpToDate ->
                        dlg.updStatus.text = Lang.s(this@MainActivity, "最新バージョンです。")
                    is UpdateChecker.ManualResult.Failed ->
                        dlg.updStatus.text = Lang.s(this@MainActivity, "確認に失敗しました（オフライン？）。") + "\n" + r.reason
                }
            }
        }
        dlg.updInstallBtn.setOnClickListener {
            updApkId?.let { UpdateChecker.openDownload(this, it) }
        }
        // ポータル表示（試作）：柱寸法・角度を保存して開始
        dlg.portalWCm.setText(Prefs.portalPillarWCm(this).toString())
        dlg.portalHCm.setText(Prefs.portalPillarHCm(this).toString())
        dlg.portalLeanDeg.setText(Prefs.portalLeanDeg(this).toString())
        dlg.portalFlipX.isChecked = Prefs.portalFlipX(this)
        dlg.portalStartBtn.setOnClickListener {
            Prefs.setPortal(
                this,
                dlg.portalWCm.text.toString().toFloatOrNull() ?: 20f,
                dlg.portalHCm.text.toString().toFloatOrNull() ?: 40f,
                dlg.portalLeanDeg.text.toString().toFloatOrNull() ?: 15f,
                dlg.portalFlipX.isChecked
            )
            startActivity(Intent(this, PortalActivity::class.java))
        }
        // 表示言語（この端末のみ）
        fun refreshLangBtns() {
            val en = Prefs.lang(this) == "en"
            dlg.langJaBtn.alpha = if (en) 0.55f else 1f
            dlg.langEnBtn.alpha = if (en) 1f else 0.55f
            dlg.langNote.text = if (en)
                "Switch the display language and theme of this device (set per device)."
            else "この端末の表示言語とテーマを切り替えます（端末ごとに設定されます）。"
        }
        refreshLangBtns()
        dlg.langJaBtn.setOnClickListener {
            Prefs.setLang(this, "ja")
            refreshLangBtns()
            applyDialogLang(dlg)
            applyLanguage()
        }
        dlg.langEnBtn.setOnClickListener {
            Prefs.setLang(this, "en")
            refreshLangBtns()
            applyDialogLang(dlg)
            applyLanguage()
        }
        // UIテーマ（この端末のみ）。切り替えると画面が作り直される。文言は applyDialogLang 側で設定する
        fun refreshThemeBtns() {
            val light = Prefs.uiTheme(this) == "light"
            dlg.themeDarkBtn.alpha = if (light) 0.55f else 1f
            dlg.themeLightBtn.alpha = if (light) 1f else 0.55f
        }
        refreshThemeBtns()
        dlg.themeDarkBtn.setOnClickListener {
            Prefs.setUiTheme(this, "dark")
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        }
        dlg.themeLightBtn.setOnClickListener {
            Prefs.setUiTheme(this, "light")
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        }
        applyDialogLang(dlg)
        // ホログラム設定（モデル・頭足配置は全端末で同期、配置位置はこの端末のみ）
        var holoModelCur = ""
        var holoFlipCur = false
        fun refreshHolo() {
            val en = Prefs.lang(this) == "en"
            dlg.holoFlipBtn.text = (if (en) "Vertical flip: " else "上下反転：") + if (holoFlipCur) "ON" else "OFF"
            dlg.holoFlipBtn.alpha = if (holoFlipCur) 1f else 0.55f
            val pos = Prefs.holoPosition(this)
            dlg.holoPosFrontBtn.alpha = if (pos == "front") 1f else 0.55f
            dlg.holoPosBackBtn.alpha = if (pos == "back") 1f else 0.55f
            dlg.holoPosRightBtn.alpha = if (pos == "right") 1f else 0.55f
            dlg.holoPosLeftBtn.alpha = if (pos == "left") 1f else 0.55f
            dlg.holoPosTopBtn.alpha = if (pos == "top") 1f else 0.55f
            dlg.holoModelName.text = when {
                holoModelCur.isEmpty() -> if (en) "(Not selected: AliciaSolid.vrm)" else "（未選択：AliciaSolid.vrm）"
                holoModelCur.startsWith("local:") -> "📁 " + holoModelCur.removePrefix("local:")
                else -> holoModelCur
            }
        }
        refreshHolo()
        val holoUid = Repo.uid()
        if (holoUid != null) {
            lifecycleScope.launch {
                val (m, _, f) = Repo.fetchHoloSettings(holoUid)
                holoModelCur = m ?: ""
                holoFlipCur = f
                refreshHolo()
            }
        }
        dlg.holoFlipBtn.setOnClickListener {
            holoFlipCur = !holoFlipCur
            refreshHolo()
            val u = Repo.uid() ?: return@setOnClickListener
            val flipNow = holoFlipCur
            lifecycleScope.launch {
                Repo.writeHoloSettings(u, mapOf("holoFlip" to flipNow), Prefs.deviceName(this@MainActivity))
                // 表示中なら全端末へ即反映する
                if (stateMap?.get("active") == true) {
                    Repo.holoDoc(u)?.set(
                        mapOf("flip" to flipNow, "updatedAt" to FieldValue.serverTimestamp()),
                        com.google.firebase.firestore.SetOptions.merge()
                    )
                }
            }
        }
        dlg.holoPosFrontBtn.setOnClickListener { Prefs.setHoloPosition(this, "front"); refreshHolo() }
        dlg.holoPosBackBtn.setOnClickListener { Prefs.setHoloPosition(this, "back"); refreshHolo() }
        dlg.holoPosRightBtn.setOnClickListener { Prefs.setHoloPosition(this, "right"); refreshHolo() }
        dlg.holoPosLeftBtn.setOnClickListener { Prefs.setHoloPosition(this, "left"); refreshHolo() }
        dlg.holoPosTopBtn.setOnClickListener { Prefs.setHoloPosition(this, "top"); refreshHolo() }
        dlg.holoModelPickBtn.setOnClickListener {
            showVrmThumbPicker(holoModelCur) { picked ->
                holoModelCur = picked
                refreshHolo()
                val u = Repo.uid() ?: return@showVrmThumbPicker
                lifecycleScope.launch {
                    Repo.writeHoloSettings(u, mapOf("holoModel" to picked), Prefs.deviceName(this@MainActivity))
                }
            }
        }
        dlg.deviceNameInput.setText(Prefs.deviceName(this))
        dlg.saveDeviceBtn.setOnClickListener {
            Prefs.setDeviceName(this, dlg.deviceNameInput.text.toString().trim().ifEmpty { Build.MODEL ?: "Android" })
            Repo.heartbeat(this)
            Toast.makeText(this, "端末名を保存しました", Toast.LENGTH_SHORT).show()
        }
        fun refreshSound() {
            dlg.soundBtn.text = if (Prefs.soundEnabled(this)) "🔊 音：ON（位置アラームは振動のみ）" else "🔇 音：OFF（振動のみ）"
        }
        refreshSound()
        settingsSoundRefresh = { refreshSound() }
        dlg.soundBtn.setOnClickListener {
            val next = !Prefs.soundEnabled(this)
            Prefs.setSoundEnabled(this, next)
            refreshSound()
            applyLanguage() // テスト鳴動／テスト振動の表記を合わせる
            // 全端末へ同期する
            val u = Repo.uid()
            if (u != null) {
                lifecycleScope.launch {
                    Repo.writeSoundEnabled(u, next, Prefs.deviceName(this@MainActivity))
                    // 音楽鳴動中に音OFFにしたら鳴動を停止する（全端末）
                    if (!next) {
                        try {
                            val snap = Repo.stateDoc(u)?.get()?.await()
                            // 位置アラームは元々振動のみなので音OFFでは止めない
                            val ringing = snap?.getBoolean("ringing") == true && snap.getString("ringKind") != "loc"
                            val test = snap?.get("test") as? Map<*, *>
                            val testUntil = (test?.get("until") as? Number)?.toLong() ?: 0L
                            if (ringing || testUntil > TimeSync.now(this@MainActivity)) {
                                Repo.writeStop(
                                    u, Prefs.deviceName(this@MainActivity),
                                    snap?.getString("alarmId")
                                )
                            }
                        } catch (e: Exception) { /* 停止に失敗しても音OFF自体は成立させる */ }
                    }
                }
            }
        }
        fun refreshTrack() {
            val t = Prefs.trackName(this)
            dlg.trackBtn.text = when {
                t.isEmpty() -> "🎵 曲：なし（ビープ音）"
                Bgm.isLocal(t) -> "🎵 曲：📁 " + Bgm.bare(t).removeSuffix(".mp3") + "（端末内ファイル）"
                else -> "🎵 曲：" + t.removeSuffix(".mp3")
            }
            dlg.trackHint.text = when {
                t.isEmpty() -> "曲を指定すると各端末にダウンロードされ、鳴動時に再生されます。見つからない場合はビープ音になります。"
                Bgm.isLocal(t) && Bgm.exists(this, t) -> "「${Bgm.bare(t)}」はこの端末に保存済みです（端末内ファイル）。"
                Bgm.isLocal(t) -> "「${Bgm.bare(t)}」をクラウドからダウンロード中…（終わると保存済みに変わります）"
                Bgm.exists(this, t) -> "「$t」はこの端末にダウンロード済みです。"
                else -> "「$t」はまだこの端末にありません。鳴動時はビープ音になります（アプリを開いた時／定期同期で自動ダウンロードします）。"
            }
        }
        refreshTrack()
        settingsTrackRefresh = { refreshTrack() }
        dlg.localFileBtn.setOnClickListener { pickBgmFile.launch(arrayOf("audio/*")) }
        settingsP2pStatus = { msg -> dlg.p2pStatus.text = msg }
        dlg.trackBtn.setOnClickListener {
            lifecycleScope.launch {
                val entries = Bgm.fetchList(this@MainActivity)
                val locals = Prefs.localFiles(this@MainActivity).sorted()
                if (entries.isEmpty() && locals.isEmpty()) {
                    Toast.makeText(this@MainActivity, "曲リストを取得できませんでした", Toast.LENGTH_LONG).show()
                    return@launch
                }
                // 選択肢は（値，ラベル）。端末内ファイルは "local:名前" が値になる
                val options = mutableListOf<Pair<String, String>>()
                options.add("" to "なし（ビープ音）")
                for (e in entries) {
                    options.add(e.file to (e.file.removeSuffix(".mp3") + if (e.author.isNotEmpty()) "（${e.author}）" else ""))
                }
                for (nm in locals) {
                    options.add("local:$nm" to ("📁 " + nm.removeSuffix(".mp3") + "（端末内ファイル）"))
                }
                val labels = options.map { it.second }.toTypedArray()
                val cur = Prefs.trackName(this@MainActivity)
                val checked = options.indexOfFirst { it.first == cur }.coerceAtLeast(0)
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("🎵 鳴動曲を選ぶ")
                    .setSingleChoiceItems(labels, checked) { d, which ->
                        val name = options[which].first
                        Prefs.setTrackName(this@MainActivity, name)
                        refreshTrack()
                        // 全端末へ同期する（各端末は受け取った時点で曲を用意する）
                        val u = Repo.uid()
                        if (u != null) {
                            lifecycleScope.launch { Repo.writeTrackName(u, name, Prefs.deviceName(this@MainActivity)) }
                        }
                        if (name.isNotEmpty() && !Bgm.isLocal(name)) {
                            lifecycleScope.launch {
                                val ok = Bgm.ensureDownloaded(this@MainActivity, name)
                                Toast.makeText(
                                    this@MainActivity,
                                    if (ok) "曲をダウンロードしました" else "ダウンロードに失敗しました。鳴動時はビープ音になります",
                                    Toast.LENGTH_LONG
                                ).show()
                                refreshTrack()
                            }
                        }
                        d.dismiss()
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
        }
        fun refreshTime() {
            dlg.ntpBtn.text = "🕐 時刻サーバー：" + Prefs.timeServer(this)
            val st = Prefs.timeSyncStatus(this)
            dlg.timeSyncStatus.text = if (st.isEmpty())
                "まだ同期していません。「時刻を同期」を押すと全端末いっせいに補正します。"
            else st
        }
        refreshTime()
        settingsTimeRefresh = { refreshTime() }
        dlg.ntpBtn.setOnClickListener {
            val servers = TimeSync.SERVERS
            val checked = servers.indexOf(Prefs.timeServer(this)).coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("🕐 時刻サーバーを選ぶ")
                .setSingleChoiceItems(servers.toTypedArray(), checked) { d, which ->
                    val server = servers[which]
                    Prefs.setTimeServer(this, server)
                    refreshTime()
                    // 全端末へ同期し、この端末は新しいサーバーで補正し直す
                    val u = Repo.uid()
                    if (u != null) {
                        lifecycleScope.launch {
                            Repo.writeTimeServer(u, server, Prefs.deviceName(this@MainActivity))
                            TimeSync.calibrate(this@MainActivity, server)
                            refreshTime()
                        }
                    }
                    d.dismiss()
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }
        dlg.syncTimeBtn.setOnClickListener {
            val server = Prefs.timeServer(this)
            val u = Repo.uid() ?: return@setOnClickListener
            val nonce = System.currentTimeMillis()
            lastSyncRequestedAt = nonce
            lifecycleScope.launch {
                Repo.writeSyncRequest(u, server, Prefs.deviceName(this@MainActivity), nonce)
                // 自分も即同期する（他端末は設定の変更を受けて同期する）
                val ok = TimeSync.calibrate(this@MainActivity, server)
                refreshTime()
                Toast.makeText(
                    this@MainActivity,
                    if (ok != null) "時刻を同期しました" else "同期に失敗しました（通信状態を確認してください）",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        dlg.batteryBtn.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        dlg.autostartBtn.setOnClickListener {
            // メーカー独自の自動起動・バックグラウンド管理画面を試し、無ければアプリ情報へ
            val candidates = listOf(
                ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
                ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
                ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
                ComponentName("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity")
            )
            var opened = false
            for (cn in candidates) {
                try {
                    startActivity(Intent().setComponent(cn))
                    opened = true
                    break
                } catch (e: Exception) { /* 次の候補へ */ }
            }
            if (!opened) {
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    opened = true
                } catch (e: Exception) { }
            }
            Toast.makeText(
                this,
                if (opened) "設定画面で「同期アラーム」の自動起動とバックグラウンド実行を許可してください"
                else "設定画面を開けませんでした。端末の設定からアプリ情報を開いてください",
                Toast.LENGTH_LONG
            ).show()
        }
        fun refreshExact() {
            val am = getSystemService(AlarmManager::class.java)
            val ok = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am?.canScheduleExactAlarms() == true
            dlg.exactBtn.text = if (ok) "正確なアラーム：許可済み" else "正確なアラーム：許可する"
            dlg.exactBtn.isEnabled = !ok
        }
        refreshExact()
        dlg.exactBtn.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try { startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName"))) } catch (e: Exception) { }
            }
        }
        val uid = Repo.uid()
        dlg.accountText.text = Lang.s(this, "ログイン中：") + (Repo.auth()?.currentUser?.email ?: "")
        dlg.devicesText.text = Lang.s(this, "読み込み中…")
        if (uid != null) {
            lifecycleScope.launch {
                try {
                    val snap = Repo.devicesCol(uid)!!.get().await()
                    val now = TimeSync.now(this@MainActivity)
                    val fmt = SimpleDateFormat("HH:mm", Locale.JAPAN)
                    val lines = snap.documents.map { d ->
                        val name = d.getString("name") ?: Lang.s(this@MainActivity, "（名前なし）")
                        val last = d.getTimestamp("lastSeen")?.toDate()?.time ?: 0L
                        val online = last > 0 && now - last < 75000
                        val mine = if (d.id == Prefs.deviceId(this@MainActivity)) Lang.s(this@MainActivity, "（この端末）") else ""
                        (if (online) "🟢 " else "⚪ ") + name + mine +
                            (if (online) " " + Lang.s(this@MainActivity, "接続中") else if (last > 0) " " + Lang.s(this@MainActivity, "最終確認") + " " + fmt.format(Date(last)) else "")
                    }
                    dlg.devicesText.text = if (lines.isEmpty()) Lang.s(this@MainActivity, "端末情報はまだありません") else lines.joinToString("\n")
                } catch (e: Exception) {
                    dlg.devicesText.text = "端末一覧を取得できませんでした"
                }
            }
        }
        val dialog = AlertDialog.Builder(this)
            .setView(dlg.root)
            .create()
        dlg.settingsTitle.text = "⚙️ " + Lang.s(this, "設定")
        dlg.settingsCloseBtn.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener { settingsSoundRefresh = null; settingsTrackRefresh = null; settingsTimeRefresh = null }
        dlg.logoutBtn.setOnClickListener {
            Repo.auth()?.signOut()
            try { signInClient?.signOut() } catch (e: Exception) { }
            dialog.dismiss()
        }
        dialog.show()
        // 設定はフルスクリーン表示にする（テーマの色も当てる）
        dialog.window?.setLayout(
            android.view.WindowManager.LayoutParams.MATCH_PARENT,
            android.view.WindowManager.LayoutParams.MATCH_PARENT
        )
        dialog.window?.setBackgroundDrawableResource(R.color.panel)
    }

    private fun updatePermWarning() {
        if (binding.mainLayout.visibility != View.VISIBLE) return
        val am = getSystemService(AlarmManager::class.java)
        val exactNg = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && am?.canScheduleExactAlarms() != true
        val pm = getSystemService(PowerManager::class.java)
        val battNg = pm?.isIgnoringBatteryOptimizations(packageName) != true
        binding.permWarnText.visibility = if (exactNg || battNg) View.VISIBLE else View.GONE
        if (exactNg || battNg) {
            binding.permWarnText.text = "⚠️ 確実に鳴らすため、⚙️設定から「正確なアラームの許可」と「電池の最適化から除外」を確認してください。"
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }
    }
}

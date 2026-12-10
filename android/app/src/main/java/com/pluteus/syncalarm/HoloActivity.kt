package com.pluteus.syncalarm

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import com.pluteus.syncalarm.databinding.ActivityHoloBinding
import org.json.JSONObject
import java.io.FileInputStream

/**
 * ホログラム表示画面（PWA版の🧍表示のAndroid版）。
 * 描画は assets/holo.html（WebView、three-vrm）が担い、状態の読み書きは
 * このクラスが Firestore state/holo に対して行う（PWA版と相互運用）。
 * ✕で全端末の表示を終了する（PWA版と同じ）。
 */
class HoloActivity : AppCompatActivity() {

    companion object {
        @Volatile
        var isOpen = false
    }

    private lateinit var binding: ActivityHoloBinding
    private var reg: ListenerRegistration? = null
    private var regSettings: ListenerRegistration? = null
    private var rangesJs: String? = null
    private var pageReady = false
    private var firstPush = true
    @Volatile private var latest: Map<String, Any?>? = null
    // モデルの作者・出典（ログ表示用に vrm.txt から引く）
    @Volatile private var modelEntries: List<VrmList.Entry> = emptyList()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isOpen = true
        LogStore.init(this)
        Thread {
            try {
                modelEntries = kotlinx.coroutines.runBlocking {
                    VrmList.fetchEntries(this@HoloActivity)
                }
            } catch (e: Exception) { }
            runOnUiThread { pushState() }
        }.start()
        binding = ActivityHoloBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideSystemBars()

        val wv = binding.holoWeb
        wv.setBackgroundColor(0xFF000000.toInt())
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        @Suppress("DEPRECATION")
        wv.settings.allowFileAccess = true // android_asset のページ自体を読むため
        wv.settings.mediaPlaybackRequiresUserGesture = false
        wv.addJavascriptInterface(Bridge(), "AndroidHolo")
        // モデル・モーションのファイルは端末内キャッシュ（HoloCache）経由で読む
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                val kind = HoloCache.kindOf(url) ?: return null
                return try {
                    var f = HoloCache.fileFor(this@HoloActivity, kind, url)
                    if (!f.exists() || f.length() <= 0) {
                        f = HoloCache.download(this@HoloActivity, kind, url) ?: return null
                    }
                    val res = WebResourceResponse("application/octet-stream", null, FileInputStream(f))
                    res.responseHeaders = mapOf("Access-Control-Allow-Origin" to "*")
                    res
                } catch (e: Exception) {
                    null // 失敗したら通常のネットワーク読み込みに任せる
                }
            }
        }
        wv.loadUrl("file:///android_asset/holo.html")

        binding.holoCloseBtn.setOnClickListener {
            val uid = Repo.uid()
            if (uid != null) {
                Repo.holoDoc(uid)?.update(
                    mapOf(
                        "active" to false,
                        "stoppedBy" to Prefs.deviceName(this)
                    )
                )
            }
            finish()
        }
        val uid = Repo.uid()
        if (uid == null) {
            finish()
            return
        }
        reg = Repo.holoDoc(uid)?.addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) return@addSnapshotListener
            val data = snap.data ?: return@addSnapshotListener
            if (data["active"] != true) {
                if (!isFinishing) finish()
                return@addSnapshotListener
            }
            latest = data
            pushState()
        }
        // スライダー可動域（サイズ最大・垂直位置の最小/最大）は設定経由で全端末共通
        regSettings = Repo.settingsDoc(uid)?.addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) return@addSnapshotListener
            val sm = snap.getDouble("holoSizeMax")
            val pn = snap.getDouble("holoPanMin")
            val px = snap.getDouble("holoPanMax")
            if (sm == null && pn == null && px == null) return@addSnapshotListener
            val r = JSONObject()
            r.put("sizeMax", sm ?: 3.0)
            r.put("panMin", pn ?: 0.0)
            r.put("panMax", px ?: 1.0)
            val js = "window.applyRangesFromNative&&window.applyRangesFromNative(" + JSONObject.quote(r.toString()) + ")"
            rangesJs = js
            runOnUiThread { binding.holoWeb.evaluateJavascript(js, null) }
        }
    }

    private fun pushState() {
        val data = latest ?: return
        if (!pageReady) return
        val myId = Prefs.deviceId(this)
        val view = data["view"] as? Map<*, *>
        val viewBy = data["viewBy"] as? String
        val applyView = firstPush || (viewBy != null && viewBy != myId)
        firstPush = false
        val motion = data["motion"] as? Map<*, *>
        val json = JSONObject()
        json.put("model", (data["model"] as? String) ?: "")
        // 表示中モデルの作者・出典（ページ側の読み込みログに付ける）
        val curModel = (data["model"] as? String) ?: ""
        val me = modelEntries.firstOrNull { it.file == curModel }
        if (me != null) {
            val mi = JSONObject()
            mi.put("author", me.author)
            mi.put("url", me.url)
            json.put("modelInfo", mi)
        }
        if (motion != null) {
            val m = JSONObject()
            m.put("name", (motion["name"] as? String) ?: "")
            m.put("startedAtMs", (motion["startedAtMs"] as? Number)?.toLong() ?: 0L)
            m.put("seq", (motion["seq"] as? Number)?.toInt() ?: 0)
            json.put("motion", m)
        } else {
            json.put("motion", JSONObject.NULL)
        }
        if (view != null) {
            val v = JSONObject()
            v.put("rotY", (view["rotY"] as? Number)?.toDouble() ?: 0.0)
            v.put("camDist", (view["camDist"] as? Number)?.toDouble() ?: 0.0)
            v.put("pan", (view["pan"] as? Number)?.toDouble() ?: 0.0)
            v.put("offX", (view["offX"] as? Number)?.toDouble() ?: 0.0)
            v.put("offZ", (view["offZ"] as? Number)?.toDouble() ?: 0.0)
            v.put("fov", (view["fov"] as? Number)?.toDouble() ?: 32.0)
            v.put("topFov", (view["topFov"] as? Number)?.toDouble() ?: 32.0)
            v.put("scale", (view["scale"] as? Number)?.toDouble() ?: 1.0)
            json.put("view", v)
        }
        json.put("flip", (data["flip"] as? Boolean) ?: false)
        // 次モーション一斉切替用：準備要求・準備完了・表示中端末
        val prep = data["prep"] as? Map<*, *>
        if (prep != null) {
            val p = JSONObject()
            p.put("name", (prep["name"] as? String) ?: "")
            p.put("seq", (prep["seq"] as? Number)?.toInt() ?: 0)
            p.put("by", (prep["by"] as? String) ?: "")
            p.put("atMs", (prep["atMs"] as? Number)?.toLong() ?: 0L)
            json.put("prep", p)
        } else {
            json.put("prep", JSONObject.NULL)
        }
        val ready = data["ready"] as? Map<*, *>
        val readyJson = JSONObject()
        if (ready != null) {
            for ((k, v) in ready) {
                if (k is String && v is Number) readyJson.put(k, v.toInt())
            }
        }
        json.put("ready", readyJson)
        val viewers = data["viewers"] as? Map<*, *>
        val viewersJson = JSONObject()
        if (viewers != null) {
            for ((k, v) in viewers) {
                if (k is String && v is Number) viewersJson.put(k, v.toLong())
            }
        }
        json.put("viewers", viewersJson)
        json.put("deviceId", myId)
        json.put("applyView", applyView)
        json.put("offsetMs", Prefs.timeOffsetMs(this))
        json.put("position", Prefs.holoPosition(this))
        val js = "window.HoloApp&&window.HoloApp.setState(" + JSONObject.quote(json.toString()) + ")"
        val rjs = rangesJs
        runOnUiThread {
            binding.holoWeb.evaluateJavascript(js, null)
            // ページ読み込み前に届いた可動域も、状態プッシュのついでに確実に渡す
            if (rjs != null) binding.holoWeb.evaluateJavascript(rjs, null)
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun ready() {
            pageReady = true
            pushState()
        }

        @JavascriptInterface
        fun writeView(jsonStr: String) {
            val uid = Repo.uid() ?: return
            try {
                val o = JSONObject(jsonStr)
                val view = mapOf(
                    "rotY" to o.optDouble("rotY", 0.0),
                    "zoom" to o.optDouble("zoom", 1.0),
                    "pan" to o.optDouble("pan", 0.0),
                    "offX" to o.optDouble("offX", 0.0),
                    "offZ" to o.optDouble("offZ", 0.0),
                    "fov" to o.optDouble("fov", 32.0),
                    "topFov" to o.optDouble("topFov", 32.0),
                    "scale" to o.optDouble("scale", 1.0)
                )
                Repo.holoDoc(uid)?.set(
                    mapOf("view" to view, "viewBy" to Prefs.deviceId(this@HoloActivity)),
                    SetOptions.merge()
                )
            } catch (e: Exception) {
            }
        }

        @JavascriptInterface
        fun writeMotion(jsonStr: String) {
            val uid = Repo.uid() ?: return
            val doc = Repo.holoDoc(uid) ?: return
            try {
                val o = JSONObject(jsonStr)
                val name = o.optString("name", "")
                val startedAtMs = o.optLong("startedAtMs", 0L)
                val seq = o.optInt("seq", 0)
                if (name.isEmpty() || seq <= 0) return
                doc.get().addOnSuccessListener { snap ->
                    if (snap == null || !snap.exists()) return@addOnSuccessListener
                    if (snap.getBoolean("active") != true) return@addOnSuccessListener
                    val cur = snap.get("motion") as? Map<*, *>
                    val curSeq = (cur?.get("seq") as? Number)?.toInt() ?: 0
                    if (curSeq != seq - 1) return@addOnSuccessListener // 他端末が先に進めた
                    doc.set(
                        mapOf(
                            "motion" to mapOf(
                                "name" to name,
                                "startedAtMs" to startedAtMs,
                                "seq" to seq
                            )
                        ),
                        SetOptions.merge()
                    )
                }
            } catch (e: Exception) {
            }
        }

        @JavascriptInterface
        fun log(cat: String, msg: String) {
            LogStore.add(cat, msg)
        }

        /** スライダー可動域（サイズ最大・垂直位置の最小/最大）を全端末共通の設定へ書く。 */
        @JavascriptInterface
        fun setRanges(sizeMax: Double, panMin: Double, panMax: Double) {
            val uid = Repo.uid() ?: return
            Repo.settingsDoc(uid)?.set(
                mapOf(
                    "holoSizeMax" to sizeMax,
                    "holoPanMin" to panMin,
                    "holoPanMax" to panMax,
                    "holoUpdatedBy" to Prefs.deviceName(this@HoloActivity)
                ),
                SetOptions.merge()
            )
        }

        private fun nowSrv(): Long =
            System.currentTimeMillis() + Prefs.timeOffsetMs(this@HoloActivity)

        /** 表示中端末としての生存通知（viewers）。 */
        @JavascriptInterface
        fun heartbeat() {
            val uid = Repo.uid() ?: return
            Repo.holoDoc(uid)?.set(
                mapOf("viewers" to mapOf(Prefs.deviceId(this@HoloActivity) to nowSrv())),
                SetOptions.merge()
            )
        }

        /** 次モーションの準備完了を記録する（ready）。 */
        @JavascriptInterface
        fun writeReady(seq: Int) {
            val uid = Repo.uid() ?: return
            Repo.holoDoc(uid)?.set(
                mapOf("ready" to mapOf(Prefs.deviceId(this@HoloActivity) to seq)),
                SetOptions.merge()
            )
        }

        /** 次モーションの準備要求（prep）。現在の次の seq のときだけ受け付ける。 */
        @JavascriptInterface
        fun writePrep(jsonStr: String) {
            val uid = Repo.uid() ?: return
            val doc = Repo.holoDoc(uid) ?: return
            try {
                val o = JSONObject(jsonStr)
                val name = o.optString("name", "")
                val seq = o.optInt("seq", 0)
                if (name.isEmpty() || seq <= 0) return
                doc.get().addOnSuccessListener { snap ->
                    if (snap == null || !snap.exists()) return@addOnSuccessListener
                    if (snap.getBoolean("active") != true) return@addOnSuccessListener
                    val cur = snap.get("motion") as? Map<*, *>
                    val curSeq = (cur?.get("seq") as? Number)?.toInt() ?: 0
                    if (curSeq != seq - 1) return@addOnSuccessListener
                    val curPrep = snap.get("prep") as? Map<*, *>
                    val curPrepSeq = (curPrep?.get("seq") as? Number)?.toInt() ?: 0
                    if (curPrepSeq > curSeq) return@addOnSuccessListener // 既に準備中
                    doc.set(
                        mapOf(
                            "prep" to mapOf(
                                "name" to name,
                                "seq" to seq,
                                "by" to Prefs.deviceId(this@HoloActivity),
                                "atMs" to nowSrv()
                            )
                        ),
                        SetOptions.merge()
                    )
                }
            } catch (e: Exception) {
            }
        }

        /** 全端末の準備がそろった時点で、開始時刻つきでモーションを確定する。 */
        @JavascriptInterface
        fun commitPrep(jsonStr: String) {
            val uid = Repo.uid() ?: return
            val doc = Repo.holoDoc(uid) ?: return
            try {
                val o = JSONObject(jsonStr)
                val name = o.optString("name", "")
                val seq = o.optInt("seq", 0)
                val startedAtMs = o.optLong("startedAtMs", 0L)
                if (name.isEmpty() || seq <= 0 || startedAtMs <= 0L) return
                doc.get().addOnSuccessListener { snap ->
                    if (snap == null || !snap.exists()) return@addOnSuccessListener
                    if (snap.getBoolean("active") != true) return@addOnSuccessListener
                    val curPrep = snap.get("prep") as? Map<*, *>
                    val curPrepSeq = (curPrep?.get("seq") as? Number)?.toInt() ?: 0
                    if (curPrepSeq != seq) return@addOnSuccessListener // 準備要求が変わっている
                    val cur = snap.get("motion") as? Map<*, *>
                    val curSeq = (cur?.get("seq") as? Number)?.toInt() ?: 0
                    if (curSeq >= seq) return@addOnSuccessListener // 既に切り替わっている
                    doc.set(
                        mapOf(
                            "motion" to mapOf(
                                "name" to name,
                                "startedAtMs" to startedAtMs,
                                "seq" to seq
                            ),
                            "prep" to com.google.firebase.firestore.FieldValue.delete()
                        ),
                        SetOptions.merge()
                    )
                }
            } catch (e: Exception) {
            }
        }
    }

    /** 端末のステータスバー等がアクリル板に投影されないよう、没入型フルスクリーンにする。 */
    private fun hideSystemBars() {
        try {
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            val controller = androidx.core.view.WindowInsetsControllerCompat(window, binding.root)
            controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } catch (e: Exception) {
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onDestroy() {
        isOpen = false
        reg?.remove()
        reg = null
        regSettings?.remove()
        regSettings = null
        try {
            binding.holoWeb.stopLoading()
            binding.holoWeb.destroy()
        } catch (e: Exception) {
        }
        super.onDestroy()
    }
}

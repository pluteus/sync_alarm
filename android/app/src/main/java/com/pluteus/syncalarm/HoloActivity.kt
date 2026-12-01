package com.pluteus.syncalarm

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import com.pluteus.syncalarm.databinding.ActivityHoloBinding
import org.json.JSONObject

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
    private var pageReady = false
    private var firstPush = true
    @Volatile private var latest: Map<String, Any?>? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isOpen = true
        LogStore.init(this)
        binding = ActivityHoloBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val wv = binding.holoWeb
        wv.setBackgroundColor(0xFF000000.toInt())
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        @Suppress("DEPRECATION")
        wv.settings.allowFileAccess = true // android_asset のページ自体を読むため
        wv.settings.mediaPlaybackRequiresUserGesture = false
        wv.addJavascriptInterface(Bridge(), "AndroidHolo")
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
        val posButtons = listOf(
            binding.posFront to "front",
            binding.posBack to "back",
            binding.posRight to "right",
            binding.posLeft to "left"
        )
        for ((btn, pos) in posButtons) {
            btn.setOnClickListener {
                Prefs.setHoloPosition(this, pos)
                updatePosButtons()
                pushState()
            }
        }
        updatePosButtons()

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
    }

    private fun updatePosButtons() {
        val cur = Prefs.holoPosition(this)
        val map = listOf(
            binding.posFront to "front",
            binding.posBack to "back",
            binding.posRight to "right",
            binding.posLeft to "left"
        )
        for ((btn, pos) in map) {
            btn.alpha = if (pos == cur) 1.0f else 0.45f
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
            v.put("zoom", (view["zoom"] as? Number)?.toDouble() ?: 1.0)
            v.put("pan", (view["pan"] as? Number)?.toDouble() ?: 0.0)
            json.put("view", v)
        }
        json.put("applyView", applyView)
        json.put("offsetMs", Prefs.timeOffsetMs(this))
        json.put("position", Prefs.holoPosition(this))
        val js = "window.HoloApp&&window.HoloApp.setState(" + JSONObject.quote(json.toString()) + ")"
        runOnUiThread { binding.holoWeb.evaluateJavascript(js, null) }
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
                    "pan" to o.optDouble("pan", 0.0)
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
    }

    override fun onDestroy() {
        isOpen = false
        reg?.remove()
        reg = null
        try {
            binding.holoWeb.stopLoading()
            binding.holoWeb.destroy()
        } catch (e: Exception) {
        }
        super.onDestroy()
    }
}

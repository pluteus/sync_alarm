package com.pluteus.syncalarm

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import androidx.appcompat.app.AppCompatActivity
import com.pluteus.syncalarm.databinding.ActivityLogBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** ログ画面：この端末の転送・読み込み・エラーの記録（開閉は端末ごと）。 */
class LogActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLogBinding
    private val handler = Handler(Looper.getMainLooper())
    private var lastVersion = -1L
    private val refresher = object : Runnable {
        override fun run() {
            // ユーザーが範囲選択している間は再描画しない（再描画すると選択が消えてしまうため）
            val selActive = binding.logText.selectionStart >= 0 &&
                binding.logText.selectionEnd > binding.logText.selectionStart
            if (!selActive && LogStore.version != lastVersion) render()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogStore.init(this)
        binding = ActivityLogBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.logText.setTextIsSelectable(true) // ログは範囲選択してコピーできるようにする
        binding.logText.movementMethod = LinkMovementMethod.getInstance() // URLをタップで開けるようにする
        binding.logCloseBtn.setOnClickListener { finish() }
        binding.logClearBtn.setOnClickListener {
            LogStore.clear()
            render()
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresher) // 開いている間は1秒ごとに最新化する
    }

    override fun onPause() {
        handler.removeCallbacks(refresher)
        super.onPause()
    }

    private fun render() {
        val entries = LogStore.entries()
        lastVersion = LogStore.version
        if (entries.isEmpty()) {
            binding.logText.text = "まだ記録はありません。"
            return
        }
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.JAPAN)
        val sb = StringBuilder()
        for (e in entries) {
            sb.append(fmt.format(Date(e.at))).append("　").append(e.cat).append("　").append(e.msg).append("\n")
        }
        binding.logText.text = sb.toString().trimEnd()
        // 出典元などのURLをリンク化する
        Linkify.addLinks(binding.logText, Linkify.WEB_URLS)
    }
}

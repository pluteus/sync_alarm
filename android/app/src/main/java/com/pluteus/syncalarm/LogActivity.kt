package com.pluteus.syncalarm

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.pluteus.syncalarm.databinding.ActivityLogBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** ログ画面：この端末の転送・読み込み・エラーの記録（開閉は端末ごと）。 */
class LogActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLogBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogStore.init(this)
        binding = ActivityLogBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.logCloseBtn.setOnClickListener { finish() }
        binding.logClearBtn.setOnClickListener {
            LogStore.clear()
            render()
        }
        render()
    }

    private fun render() {
        val entries = LogStore.entries()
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
    }
}

package com.pluteus.syncalarm

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.app.AppCompatActivity
import com.pluteus.syncalarm.databinding.ActivityMemoBinding

/**
 * 共有メモ画面（この端末だけで開閉する）。
 * OSキーボードは出さず、タッチスクロールとピンチでの文字サイズ変更に対応する。
 * 本文は MemoStore 経由で全端末と同期する。
 */
class MemoActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMemoBinding
    private var applyingRemote = false
    private lateinit var scaleDetector: ScaleGestureDetector

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMemoBinding.inflate(layoutInflater)
        setContentView(binding.root)
        MemoStore.start(this)

        val edit = binding.memoEdit
        edit.showSoftInputOnFocus = false // OSキーボードを出さない（入力はキーボード画面から）
        edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, MemoStore.fontSp)
        refreshFromStore()

        edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (applyingRemote) return
                MemoStore.setLocal(
                    this@MemoActivity,
                    s?.toString() ?: "",
                    edit.selectionStart.coerceAtLeast(0)
                )
            }
        })

        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val nf = (MemoStore.fontSp * detector.scaleFactor).coerceIn(12f, 44f)
                if (nf != MemoStore.fontSp) {
                    MemoStore.fontSp = nf
                    edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, nf)
                    MemoStore.saveFont(this@MemoActivity)
                }
                return true
            }
        })
        edit.setOnTouchListener { _, e ->
            scaleDetector.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP) {
                // EditText 側のカーソル配置が終わってから位置を読む
                edit.post { MemoStore.setCaret(this@MemoActivity, edit.selectionStart.coerceAtLeast(0)) }
            }
            false // EditText 本来のスクロール・選択操作は妨げない
        }

        binding.memoCloseBtn.setOnClickListener { finish() }
        MemoStore.onSyncState = { msg -> binding.memoSyncState.text = msg }
    }

    override fun onResume() {
        super.onResume()
        MemoStore.onRemoteUpdate = { refreshFromStore() }
        refreshFromStore()
    }

    override fun onPause() {
        super.onPause()
        MemoStore.onRemoteUpdate = null
        MemoStore.flushNow(this)
    }

    private fun refreshFromStore() {
        val edit = binding.memoEdit
        if (edit.text.toString() != MemoStore.text) {
            applyingRemote = true
            edit.setText(MemoStore.text)
            applyingRemote = false
        }
        val pos = MemoStore.caret.coerceIn(0, MemoStore.text.length)
        if (edit.selectionStart != pos) {
            try { edit.setSelection(pos) } catch (e: Exception) { /* 範囲外は無視 */ }
        }
    }
}

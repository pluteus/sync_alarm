package com.pluteus.syncalarm

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import androidx.activity.result.contract.ActivityResultContracts
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.pluteus.syncalarm.databinding.ActivityKeyboardBinding

/**
 * 共有キーボード画面（この端末だけで開閉する）。
 * OS標準キーボードのみ（独自キーボードは廃止した）：1行入力欄＋OSキーボードで入力する。
 * 入力した文字は MemoStore 経由で全端末の共有メモに反映される。
 */
class KeyboardActivity : AppCompatActivity() {

    private lateinit var binding: ActivityKeyboardBinding
    private var myOpenAt: Long = 0 // 排他利用：この画面を開いた時刻
    private var applyingOs = false
    private var lastOsEditAt: Long = 0 // OS入力欄をこの端末で最後に編集した時刻
    private var speechRecognizer: android.speech.SpeechRecognizer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityKeyboardBinding.inflate(layoutInflater)
        setContentView(binding.root)
        MemoStore.start(this)
        myOpenAt = TimeSync.now(this)
        MemoStore.claimScreen(this, "kbd")
        MemoStore.refreshFromServer(this) // 引き継ぎ：最新内容とキャレットを取り込む
        binding.kbdClearBtn.setOnClickListener { MemoStore.setLocal(this, "", 0); syncOsInput() }
        binding.kbdCloseBtn.setOnClickListener { finish() }
        binding.kbdDelLineBtn.setOnClickListener { deleteCurrentLine() }
        attachOutsideSwipe()
        binding.kbdToMemoBtn.setOnClickListener {
            startActivity(Intent(this, MemoActivity::class.java))
            finish()
        }
        binding.kbdCopyBtn.setOnClickListener { copyLine() }
        binding.kbdCutBtn.setOnClickListener { cutLine() }
        binding.kbdPasteBtn.setOnClickListener { pasteAtCaret() }
        binding.kbdMicBtn.setOnClickListener { onMicClick() }
        // 入力欄のスワイプでキャレットを上下左右に移動する（両モード共通）
        // ※タップ時の処理もこのリスナの中で行う（setOnTouchListener は後勝ちで
        // 　上書きされるため、別々に登録するとスワイプ側が消えてしまう）
        // 選択範囲の変化を全端末へ同期する（行内オフセット→全体位置）
        binding.kbdOsInput.onSelectionChanged = { s, e ->
            if (!applyingOs) {
                val r = lineRange()
                MemoStore.setSelection(this, r.first + s.coerceAtLeast(0), r.first + e.coerceAtLeast(0))
            }
        }
        attachCaretSwipe(binding.kbdOsInput) {
            val r = lineRange()
            MemoStore.setCaret(this, r.first + binding.kbdOsInput.selectionStart.coerceAtLeast(0))
        }
        // 物理キーボード対応：上下矢印で行移動、左右矢印は行端で行をまたぐ、Enterで改行。
        // OS入力欄の行頭でのDELは、前の行との間の改行を消して行をつなげる（効かないIMEでは「行を削除」ボタンを使う）
        binding.kbdOsInput.setOnKeyListener { _, keyCode, e ->
            if (e.action != android.view.KeyEvent.ACTION_DOWN) {
                false
            } else when (keyCode) {
                android.view.KeyEvent.KEYCODE_DPAD_UP -> { moveCaretLine(-1); true }
                android.view.KeyEvent.KEYCODE_DPAD_DOWN -> { moveCaretLine(1); true }
                android.view.KeyEvent.KEYCODE_DPAD_LEFT ->
                    if (binding.kbdOsInput.selectionStart == 0 && binding.kbdOsInput.selectionEnd == 0 &&
                        MemoStore.caret > 0
                    ) { moveCaretChar(-1); true } else false
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT ->
                    if (binding.kbdOsInput.selectionStart == (binding.kbdOsInput.text?.length ?: 0) &&
                        binding.kbdOsInput.selectionEnd == (binding.kbdOsInput.text?.length ?: 0) &&
                        MemoStore.caret < MemoStore.text.length
                    ) { moveCaretChar(1); true } else false
                android.view.KeyEvent.KEYCODE_ENTER,
                android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> { insert("\n"); syncOsInput(); true }
                android.view.KeyEvent.KEYCODE_DEL ->
                    if (binding.kbdOsInput.selectionStart == 0 && binding.kbdOsInput.selectionEnd == 0) {
                        val r = lineRange()
                        if (r.first > 0) {
                            MemoStore.setLocal(this, MemoStore.text.removeRange(r.first - 1, r.first), r.first - 1)
                            syncOsInput()
                            true
                        } else {
                            false
                        }
                    } else {
                        false
                    }
                else -> false
            }
        }

        // OSキーボードでの入力を共有メモの「現在の行」へ反映する
        binding.kbdOsInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (applyingOs) return
                lastOsEditAt = System.currentTimeMillis()
                val r = lineRange()
                val newLine = s?.toString() ?: ""
                val sel = binding.kbdOsInput.selectionStart.coerceAtLeast(0)
                MemoStore.setLocal(
                    this@KeyboardActivity,
                    MemoStore.text.substring(0, r.first) + newLine + MemoStore.text.substring(r.second),
                    r.first + sel
                )
            }
        })
        binding.kbdOsInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_NEXT || actionId == EditorInfo.IME_ACTION_DONE) {
                insert("\n")
                syncOsInput()
                true
            } else {
                false
            }
        }
        applyMode(focusOs = false)
    }

    /** 入力欄にフォーカスが無い状態で物理キーを押したら、入力欄へフォーカスを戻してから処理する。 */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN && !binding.kbdOsInput.hasFocus()) {
            val kc = event.keyCode
            if (kc == android.view.KeyEvent.KEYCODE_DEL || kc == android.view.KeyEvent.KEYCODE_ENTER ||
                kc in android.view.KeyEvent.KEYCODE_DPAD_UP..android.view.KeyEvent.KEYCODE_DPAD_RIGHT ||
                event.unicodeChar != 0
            ) {
                binding.kbdOsInput.requestFocus()
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        clipboard().addPrimaryClipChangedListener(clipListener)
        MemoStore.onRemoteUpdate = {
            if (MemoStore.screenTakenOver("kbd", myOpenAt)) { finish() } // 他の端末が後から開いた
            // OS入力欄にフォーカスがあっても、この端末で操作していない間はリモートのキャレット・行を反映する
            if (!binding.kbdOsInput.hasFocus() ||
                System.currentTimeMillis() - lastOsEditAt > 1000
            ) syncOsInput()
        }
        applyMode(focusOs = true) // 開いたらすぐOSキーボードを出す
    }

    override fun onPause() {
        clipboard().removePrimaryClipChangedListener(clipListener)
        super.onPause()
        MemoStore.onRemoteUpdate = null
        MemoStore.flushNow(this)
    }

    /** 現在の行をまるごと削除する（どちらの入力モードでも使えるボタン）。 */
    /** キャレットを1文字分左右に移動する。 */
    private fun moveCaretChar(d: Int) {
        val nc = (MemoStore.caret + d).coerceIn(0, MemoStore.text.length)
        if (nc != MemoStore.caret) MemoStore.setLocal(this, MemoStore.text, nc)
        syncOsInput()
    }

    /** キャレットを上下の行へ移動する（列は維持する）。 */
    private fun moveCaretLine(d: Int) {
        val lines = MemoStore.text.split("\n")
        var acc = 0
        var li = lines.lastIndex
        var col = 0
        for (i in lines.indices) {
            if (MemoStore.caret <= acc + lines[i].length) {
                li = i
                col = MemoStore.caret - acc
                break
            }
            acc += lines[i].length + 1
        }
        val tl = (li + d).coerceIn(0, lines.lastIndex)
        if (tl == li) return
        var start = 0
        for (i in 0 until tl) start += lines[i].length + 1
        val nc = start + minOf(col, lines[tl].length)
        if (nc != MemoStore.caret) MemoStore.setLocal(this, MemoStore.text, nc)
        syncOsInput()
    }

    /**
     * 一行入力エリアの「枠外」（画面の余白）でのスワイプを、キャレットの上下左右移動に割り当てる。
     * 入力欄やボタンの上のタッチは子ビューが消費するので、ここには届かない。
     */
    private fun attachOutsideSwipe() {
        val density = resources.displayMetrics.density
        val stepX = 24f * density
        val stepY = 38f * density
        var lx = 0f
        var ly = 0f
        var tracking = false
        // 枠外2本指ツイスト：メモ画面の回転（全端末共通）
        val twistDetector = TwistDetector { dir ->
            MemoStore.setRot(this@KeyboardActivity, MemoStore.rot + dir * 90)
        }
        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                // 枠外ピンチ：メモのズーム（倍率は全端末共通）
                MemoStore.setZoom(this@KeyboardActivity, MemoStore.zoom * detector.scaleFactor)
                return true
            }
        })
        binding.kbdRoot.setOnTouchListener { _, ev ->
            twistDetector.onTouch(ev)
            scaleDetector.onTouchEvent(ev)
            if (scaleDetector.isInProgress) {
                tracking = false
                return@setOnTouchListener true
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lx = ev.x
                    ly = ev.y
                    tracking = true
                    binding.kbdOsInput.requestFocus() // キャレットが見える状態で始める
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!tracking) return@setOnTouchListener false
                    var dx = ev.x - lx
                    var dy = ev.y - ly
                    while (dx >= stepX) { moveCaretChar(1); lx += stepX; dx -= stepX }
                    while (dx <= -stepX) { moveCaretChar(-1); lx -= stepX; dx += stepX }
                    while (dy >= stepY) { moveCaretLine(1); ly += stepY; dy -= stepY }
                    while (dy <= -stepY) { moveCaretLine(-1); ly -= stepY; dy += stepY }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tracking = false
                    true
                }
                else -> false
            }
        }
    }

    private fun deleteCurrentLine() {
        val t = MemoStore.text
        val r = lineRange()
        when {
            r.second < t.length -> MemoStore.setLocal(this, t.substring(0, r.first) + t.substring(r.second + 1), r.first)
            r.first > 0 -> MemoStore.setLocal(this, t.substring(0, r.first - 1), r.first - 1)
            else -> MemoStore.setLocal(this, "", 0)
        }
        syncOsInput()
    }

    private fun lineRange(): Pair<Int, Int> {
        val text = MemoStore.text
        val caret = MemoStore.caret.coerceIn(0, text.length)
        val start = if (caret <= 0) 0 else text.lastIndexOf('\n', caret - 1) + 1
        var end = text.indexOf('\n', caret)
        if (end < 0) end = text.length
        return start to end
    }

    private fun applyMode(focusOs: Boolean) {
        syncOsInput()
        if (focusOs) {
            binding.kbdOsInput.requestFocus()
            binding.kbdOsInput.post {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(binding.kbdOsInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun syncOsInput() {
        val edit = binding.kbdOsInput
        val r = lineRange()
        val line = MemoStore.text.substring(r.first, r.second)
        applyingOs = true
        if (edit.text.toString() != line) edit.setText(line)
        val off = (MemoStore.caret - r.first).coerceIn(0, line.length)
        val inLine = MemoStore.selStart >= r.first && MemoStore.selEnd <= r.second
        val ss = if (inLine) MemoStore.selStart - r.first else off
        val se = if (inLine) MemoStore.selEnd - r.first else off
        try {
            edit.setSelection(ss, se)
        } catch (e: Exception) {
            // 範囲外は無視
        }
        applyingOs = false
    }

    /** 入力欄の上下スワイプでキャレットを行移動する（左右はOS標準機能と競合するため廃止）。 */
    private fun attachCaretSwipe(target: android.view.View, onTap: (MotionEvent) -> Unit) {
        val density = resources.displayMetrics.density
        val stepY = 38f * density
        var ay = 0f
        var downX = 0f
        var downY = 0f
        var downAt = 0L
        var active = false
        target.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    active = true
                    ay = e.y
                    downX = e.x
                    downY = e.y
                    downAt = System.currentTimeMillis()
                    target.parent?.requestDisallowInterceptTouchEvent(true)
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!active) return@setOnTouchListener false
                    val dy = e.y - ay
                    var used = false
                    if (kotlin.math.abs(dy) >= stepY) {
                        val lines = MemoStore.text.split("\n")
                        val caret = MemoStore.caret.coerceIn(0, MemoStore.text.length)
                        var acc = 0
                        var li = lines.size - 1
                        var col = 0
                        for (i in lines.indices) {
                            if (caret <= acc + lines[i].length) { li = i; col = caret - acc; break }
                            acc += lines[i].length + 1
                        }
                        val nl = (li + if (dy > 0) 1 else -1).coerceIn(0, lines.size - 1)
                        if (nl != li) {
                            var np = 0
                            for (i in 0 until nl) np += lines[i].length + 1
                            MemoStore.setCaret(this, np + minOf(col, lines[nl].length))
                        }
                        ay += if (dy > 0) stepY else -stepY
                        used = true
                    }
                    if (used) {
                        syncOsInput()
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP -> {
                    active = false
                    // ほぼ動かさず短く触れた場合はタップとして扱う
                    if (System.currentTimeMillis() - downAt < 300 &&
                        kotlin.math.hypot(e.x - downX, e.y - downY) < 12f * density
                    ) onTap(e)
                    false
                }
                MotionEvent.ACTION_CANCEL -> {
                    active = false
                    false
                }
                else -> false
            }
        }
    }

    private fun insert(s: String) {
        val t = MemoStore.text
        val c = MemoStore.caret.coerceIn(0, t.length)
        MemoStore.setLocal(this, t.substring(0, c) + s + t.substring(c), c + s.length)
    }


    // ---- 行単位のコピー／切り取り／貼り付け（メモ画面と共通の操作） ----
    private fun clipboard() = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    // OSの長押しメニュー等でコピーした文字列も同期クリップボードへ取り込む
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        val clip = clipboard().primaryClip ?: return@OnPrimaryClipChangedListener
        if (clip.itemCount == 0) return@OnPrimaryClipChangedListener
        val s = clip.getItemAt(0).coerceToText(this)?.toString() ?: return@OnPrimaryClipChangedListener
        if (s.isNotEmpty() && s != MemoStore.clip) MemoStore.writeClip(this, s)
    }


    private fun copyLine() {
        val r = lineRange()
        val s = MemoStore.text.substring(r.first, r.second)
        clipboard().setPrimaryClip(ClipData.newPlainText("memo", s))
        MemoStore.writeClip(this, s) // 同期クリップボードにも書く
    }

    private fun cutLine() {
        val r = lineRange()
        val s = MemoStore.text.substring(r.first, r.second)
        clipboard().setPrimaryClip(ClipData.newPlainText("memo", s))
        MemoStore.writeClip(this, s) // 同期クリップボードにも書く
        MemoStore.setLocal(this, MemoStore.text.substring(0, r.first) + MemoStore.text.substring(r.second), r.first)
        syncOsInput()
    }

    private fun pasteAtCaret() {
        // 貼り付けの直前にサーバーから同期クリップボードを取り直す（受信漏れ対策）
        val uid = Repo.uid()
        val doc = if (uid != null) Repo.memoDoc(uid) else null
        if (doc == null) { doPaste(); return }
        doc.get(com.google.firebase.firestore.Source.SERVER)
            .addOnSuccessListener { snap ->
                val rc = snap.getString("clip")
                if (!rc.isNullOrEmpty()) {
                    MemoStore.clip = rc
                    MemoStore.clipBy = snap.getString("clipBy") ?: ""
                }
                doPaste()
            }
            .addOnFailureListener { e ->
                LogStore.add("エラー", "同期クリップボード取得失敗: " + e.message)
                doPaste()
            }
    }

    private fun doPaste() {
        val synced = if (MemoStore.clip.isNotEmpty()) MemoStore.clip else null
        val text = synced ?: run {
            val clip = clipboard().primaryClip ?: return
            if (clip.itemCount == 0) return
            clip.getItemAt(0).coerceToText(this)?.toString() ?: return
        }
        if (text != MemoStore.clip) MemoStore.writeClip(this, text)
        if (text.isNotEmpty()) {
            insert(text)
            syncOsInput()
        }
    }

    // ---- 音声入力（OS標準の音声認識。認識した文をキャレット位置に挿入する） ----
    private val micPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startListening()
        }

    private fun onMicClick() {
        if (speechRecognizer != null) {
            try { speechRecognizer?.stopListening() } catch (e: Exception) { }
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startListening()
        } else {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startListening() {
        try {
            val rec = android.speech.SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer = rec
            rec.setRecognitionListener(object : android.speech.RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val list = results?.getStringArrayList(
                        android.speech.SpeechRecognizer.RESULTS_RECOGNITION
                    )
                    val text = list?.firstOrNull() ?: ""
                    speechRecognizer = null
                    try { rec.destroy() } catch (e: Exception) { }
                    binding.kbdMicBtn.text = "🎤"
                    if (text.isNotEmpty()) {
                        insert(text)
                        syncOsInput()
                    }
                }

                override fun onError(error: Int) {
                    speechRecognizer = null
                    try { rec.destroy() } catch (e: Exception) { }
                    binding.kbdMicBtn.text = "🎤"
                }

                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                // 音声入力の言語は、設定→UIの言語に合わせる
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE,
                    if (Prefs.lang(this@KeyboardActivity) == "en") "en-US" else "ja-JP"
                )
            }
            binding.kbdMicBtn.text = "⏺"
            rec.startListening(intent)
        } catch (e: Exception) {
            speechRecognizer = null
            binding.kbdMicBtn.text = "🎤"
        }
    }

    override fun onDestroy() {
        try { speechRecognizer?.destroy() } catch (e: Exception) { }
        speechRecognizer = null
        super.onDestroy()
    }
}

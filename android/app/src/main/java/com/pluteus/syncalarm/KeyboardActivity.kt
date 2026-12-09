package com.pluteus.syncalarm

import android.content.Context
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
 * 標準はOSキーボードモード：上の1行が入力エリアで、OS標準キーボードをできるだけ大きく表示する。
 * タブで独自キー配列（ABC／123）にも切り替えられる（50音モードは廃止）。
 * Shiftキーは1回押しで次の1文字だけ大文字、ダブルタップでCAPSロック。
 * 入力した文字は MemoStore 経由で全端末の共有メモに反映される。
 */
class KeyboardActivity : AppCompatActivity() {

    companion object {
        private var savedMode = "os" // 画面の再生成でも入力モードを保つ
    }

    private lateinit var binding: ActivityKeyboardBinding
    private var mode = savedMode // os | board（独自キーボードはABC＋123統合）
    private var shiftMode = 0 // 0=オフ / 1=次の1文字だけ / 2=CAPS
    private var lastShiftTap = 0L
    private var applyingOs = false
    private var lastOsEditAt: Long = 0 // OS入力欄をこの端末で最後に編集した時刻
    private val blinkHandler = Handler(Looper.getMainLooper())
    private var caretVisible = true
    private val blinkRunnable = object : Runnable {
        override fun run() {
            caretVisible = !caretVisible
            renderLine()
            blinkHandler.postDelayed(this, 530)
        }
    }

    private data class KeySpec(val label: String, val act: String, val weight: Float = 1f, val on: Boolean = false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityKeyboardBinding.inflate(layoutInflater)
        setContentView(binding.root)
        MemoStore.start(this)
        binding.kbdCloseBtn.setOnClickListener { finish() }
        binding.kbdDelLineBtn.setOnClickListener { deleteCurrentLine() }
        // 入力欄のスワイプでキャレットを上下左右に移動する（両モード共通）
        // ※タップ時の処理もこのリスナの中で行う（setOnTouchListener は後勝ちで
        // 　上書きされるため、別々に登録するとスワイプ側が消えてしまう）
        attachCaretSwipe(binding.kbdLine) { e -> onLineTap(e) }
        attachCaretSwipe(binding.kbdOsInput) {
            val r = lineRange()
            MemoStore.setCaret(this, r.first + binding.kbdOsInput.selectionStart.coerceAtLeast(0))
        }
        // OS入力欄の行頭でのDELは、前の行との間の改行を消して行をつなげる（効かないIMEでは「行を削除」ボタンを使う）
        binding.kbdOsInput.setOnKeyListener { _, keyCode, e ->
            if (keyCode == android.view.KeyEvent.KEYCODE_DEL && e.action == android.view.KeyEvent.ACTION_DOWN &&
                binding.kbdOsInput.selectionStart == 0 && binding.kbdOsInput.selectionEnd == 0
            ) {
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
        }
        binding.tabOs.setOnClickListener { setMode("os") }
        binding.tabBoard.setOnClickListener { setMode("board") }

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
        if (mode != "os") buildBoard() // 回転による再生成時はボードを作り直す
        applyMode(focusOs = false)
    }

    override fun onResume() {
        super.onResume()
        MemoStore.onRemoteUpdate = {
            renderLine()
            // OS入力欄にフォーカスがあっても、この端末で操作していない間はリモートのキャレット・行を反映する
            if (mode == "os" && (!binding.kbdOsInput.hasFocus() ||
                    System.currentTimeMillis() - lastOsEditAt > 1000)
            ) syncOsInput()
        }
        caretVisible = true
        renderLine()
        blinkHandler.removeCallbacks(blinkRunnable)
        blinkHandler.postDelayed(blinkRunnable, 530)
        applyMode(focusOs = mode == "os") // 開いたらすぐOSキーボードを出す
    }

    override fun onPause() {
        super.onPause()
        blinkHandler.removeCallbacks(blinkRunnable)
        MemoStore.onRemoteUpdate = null
        MemoStore.flushNow(this)
    }

    /** 現在の行をまるごと削除する（どちらの入力モードでも使えるボタン）。 */
    private fun deleteCurrentLine() {
        val t = MemoStore.text
        val r = lineRange()
        when {
            r.second < t.length -> MemoStore.setLocal(this, t.substring(0, r.first) + t.substring(r.second + 1), r.first)
            r.first > 0 -> MemoStore.setLocal(this, t.substring(0, r.first - 1), r.first - 1)
            else -> MemoStore.setLocal(this, "", 0)
        }
        if (mode == "os") syncOsInput() else renderLine()
    }

    private fun lineRange(): Pair<Int, Int> {
        val text = MemoStore.text
        val caret = MemoStore.caret.coerceIn(0, text.length)
        val start = if (caret <= 0) 0 else text.lastIndexOf('\n', caret - 1) + 1
        var end = text.indexOf('\n', caret)
        if (end < 0) end = text.length
        return start to end
    }

    private fun setMode(m: String) {
        mode = m
        savedMode = m
        if (m != "os") buildBoard()
        applyMode(focusOs = m == "os")
    }



    private fun applyMode(focusOs: Boolean) {
        val isOs = mode == "os"
        binding.kbdLineScroll.visibility = if (isOs) View.GONE else View.VISIBLE
        binding.kbdOsInput.visibility = if (isOs) View.VISIBLE else View.GONE
        binding.kbdBoard.visibility = if (isOs) View.GONE else View.VISIBLE
        styleTabs()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (isOs) {
            syncOsInput()
            if (focusOs) {
                binding.kbdOsInput.requestFocus()
                binding.kbdOsInput.post {
                    imm.showSoftInput(binding.kbdOsInput, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        } else {
            imm.hideSoftInputFromWindow(binding.kbdOsInput.windowToken, 0)
            binding.kbdOsInput.clearFocus()
        }
    }

    private fun styleTabs() {
        val tabs = listOf(binding.tabOs to "os", binding.tabBoard to "board")
        for ((b, m) in tabs) {
            val active = mode == m
            b.backgroundTintList = ContextCompat.getColorStateList(this, if (active) R.color.accent else R.color.panel2)
            b.setTextColor(ContextCompat.getColor(this, if (active) R.color.bg else R.color.text))
        }
    }

    private fun syncOsInput() {
        val edit = binding.kbdOsInput
        val r = lineRange()
        val line = MemoStore.text.substring(r.first, r.second)
        applyingOs = true
        if (edit.text.toString() != line) edit.setText(line)
        val off = (MemoStore.caret - r.first).coerceIn(0, line.length)
        try { edit.setSelection(off) } catch (e: Exception) { /* 範囲外は無視 */ }
        applyingOs = false
    }

    private fun onLineTap(e: MotionEvent) {
        val tv = binding.kbdLine
        val layout = tv.layout ?: return
        val r = lineRange()
        val caretInLine = MemoStore.caret.coerceIn(0, MemoStore.text.length) - r.first
        val x = (e.x - tv.totalPaddingLeft).coerceAtLeast(0f)
        var off = layout.getOffsetForHorizontal(0, x)
        // 表示にはキャレット文字（▏）が1文字挟まっているので補正する
        if (off > caretInLine) off -= 1
        MemoStore.setCaret(this, r.first + off.coerceIn(0, r.second - r.first))
        renderLine()
    }

    private fun renderLine() {
        if (mode == "os") return // OSモードでは1行表示は入力欄そのもの
        val text = MemoStore.text
        val caret = MemoStore.caret.coerceIn(0, text.length)
        val r = lineRange()
        val before = text.substring(r.first, caret)
        val after = text.substring(caret, r.second)
        val sp = SpannableString(before + "▏" + after)
        val color = if (caretVisible) ContextCompat.getColor(this, R.color.accent) else Color.TRANSPARENT
        sp.setSpan(ForegroundColorSpan(color), before.length, before.length + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        binding.kbdLine.text = sp
        binding.kbdLine.post {
            val charW = binding.kbdLine.textSize * 0.62f
            val x = (before.length * charW - 60).toInt().coerceAtLeast(0)
            binding.kbdLineScroll.scrollTo(x, 0)
        }
    }

    /** 入力欄のスワイプでキャレット移動：左右＝1文字ずつ、上下＝行ごと（列はできるだけ維持）。 */
    private fun attachCaretSwipe(target: android.view.View, onTap: (MotionEvent) -> Unit) {
        val density = resources.displayMetrics.density
        val stepX = 26f * density
        val stepY = 38f * density
        var ax = 0f
        var ay = 0f
        var downX = 0f
        var downY = 0f
        var downAt = 0L
        var active = false
        target.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    active = true
                    ax = e.x
                    ay = e.y
                    downX = e.x
                    downY = e.y
                    downAt = System.currentTimeMillis()
                    target.parent?.requestDisallowInterceptTouchEvent(true)
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!active) return@setOnTouchListener false
                    val dx = e.x - ax
                    val dy = e.y - ay
                    var used = false
                    if (kotlin.math.abs(dx) >= stepX) {
                        val steps = (dx / stepX).toInt()
                        MemoStore.setCaret(this, MemoStore.caret + steps)
                        ax += steps * stepX
                        used = true
                    }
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
                        renderLine()
                        if (mode == "os") syncOsInput()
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
        if (shiftMode == 1) { shiftMode = 0; buildBoard() }
        renderLine()
    }

    private fun backspace() {
        val t = MemoStore.text
        val c = MemoStore.caret.coerceIn(0, t.length)
        if (c <= 0) return
        MemoStore.setLocal(this, t.substring(0, c - 1) + t.substring(c), c - 1)
        renderLine()
    }

    private fun onAction(act: String) {
        when {
            act == "enter" -> insert("\n")
            act == "space" -> insert(" ")
            act == "left" -> { MemoStore.setCaret(this, MemoStore.caret - 1); renderLine() }
            act == "right" -> { MemoStore.setCaret(this, MemoStore.caret + 1); renderLine() }
            act == "shift" -> {
                // 1回押し=次の1文字だけ、ダブルタップ=CAPS（もう1回押しで解除）
                val now = SystemClock.uptimeMillis()
                shiftMode = when {
                    shiftMode == 2 -> 0
                    shiftMode == 1 && now - lastShiftTap < 350 -> 2
                    else -> 1
                }
                lastShiftTap = now
                buildBoard()
            }
            act == "mode:os" -> setMode("os")
            act == "mode:board" -> setMode("board")
            act.startsWith("ch:") -> insert(act.substring(3))
        }
    }

    private fun makeKey(spec: KeySpec): Button {
        val b = Button(this)
        b.text = spec.label
        b.textSize = 20f
        b.minWidth = 0
        b.minHeight = 0
        b.setPadding(0, 0, 0, 0)
        b.setTextColor(ContextCompat.getColor(this, if (spec.on) R.color.bg else R.color.text))
        b.setBackgroundColor(ContextCompat.getColor(this, if (spec.on) R.color.accent else R.color.panel2))
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, spec.weight)
        val m = (3 * resources.displayMetrics.density).toInt()
        lp.setMargins(m, m, m, m)
        b.layoutParams = lp
        return b
    }

    private fun attachBackspace(b: Button) {
        val h = Handler(Looper.getMainLooper())
        var repeater: Runnable? = null
        b.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    backspace()
                    val r = object : Runnable {
                        override fun run() { backspace(); h.postDelayed(this, 60) }
                    }
                    repeater = r
                    h.postDelayed(r, 420)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    repeater?.let { h.removeCallbacks(it) }
                    repeater = null
                    true
                }
                else -> false
            }
        }
    }

    private fun addRow(specs: List<KeySpec>) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        for (spec in specs) {
            val b = makeKey(spec)
            if (spec.act == "back") attachBackspace(b) else b.setOnClickListener { onAction(spec.act) }
            row.addView(b)
        }
        binding.kbdBoard.addView(row)
    }

    private fun buildBoard() {
        binding.kbdBoard.removeAllViews()
        val chAbc = { c: Char ->
            val out = if (shiftMode > 0) c.uppercaseChar() else c
            KeySpec(out.toString(), "ch:$out")
        }
        val chPlain = { c: Char -> KeySpec(c.toString(), "ch:$c") }
        if (mode == "board") {
            // ABCと123を共通化した統合キーボード（数字・英字・記号を1画面に）
            addRow("1234567890".map(chPlain))
            addRow("qwertyuiop".map(chAbc))
            addRow("asdfghjkl".map(chAbc))
            addRow(listOf(KeySpec(if (shiftMode == 2) "⇧⇧" else "⇧", "shift", 1.7f, shiftMode > 0)) + "zxcvbnm".map(chAbc) + listOf(KeySpec("⌫", "back", 1.7f)))
            addRow("-/:;()¥&@\"".map(chPlain))
            addRow("。、・？！〜％＃＊".map(chPlain))
            addRow(listOf(
                KeySpec("OS", "mode:os"),
                KeySpec("◀", "left"), KeySpec("スペース", "space", 4f),
                KeySpec("▶", "right"), KeySpec("改行", "enter", 1.7f)
            ))
        }
        renderLine()
    }
}

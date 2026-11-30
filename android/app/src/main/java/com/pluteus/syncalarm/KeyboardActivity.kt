package com.pluteus.syncalarm

import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.MotionEvent
import android.widget.Button
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.pluteus.syncalarm.databinding.ActivityKeyboardBinding

/**
 * 全画面キーボード画面（この端末だけで開閉する）。
 * 上の1行が入力中の行で、下は独自キー配列のキーボード。
 * 入力した文字は MemoStore 経由で全端末の共有メモに反映される。OSキーボードは使わない。
 */
class KeyboardActivity : AppCompatActivity() {
    private lateinit var binding: ActivityKeyboardBinding
    private var mode = "kana" // kana | abc | num
    private var shift = false
    private val blinkHandler = Handler(Looper.getMainLooper())
    private var caretVisible = true
    private val blinkRunnable = object : Runnable {
        override fun run() {
            caretVisible = !caretVisible
            renderLine()
            blinkHandler.postDelayed(this, 530)
        }
    }

    companion object {
        val KANA_ROWS = listOf(
            "あいうえお", "かきくけこ", "さしすせそ", "たちつてと", "なにぬねの",
            "はひふへほ", "まみむめも", "やゆよ、。", "らりるれろ", "わをんー・"
        )
        val DAKU_NEXT: Map<Char, Char> = buildMap {
            listOf(
                "かが", "きぎ", "くぐ", "けげ", "こご",
                "さざ", "しじ", "すず", "せぜ", "そぞ",
                "ただ", "ちぢ", "つづっ", "てで", "とど",
                "はばぱ", "ひびぴ", "ふぶぷ", "へべぺ", "ほぼぽ",
                "あぁ", "いぃ", "うぅ", "えぇ", "おぉ",
                "やゃ", "ゆゅ", "よょ", "わゎ"
            ).forEach { cyc ->
                cyc.forEachIndexed { i, ch -> put(ch, cyc[(i + 1) % cyc.length]) }
            }
        }
    }

    private data class KeySpec(val label: String, val act: String, val weight: Float = 1f, val on: Boolean = false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityKeyboardBinding.inflate(layoutInflater)
        setContentView(binding.root)
        MemoStore.start(this)
        binding.kbdCloseBtn.setOnClickListener { finish() }
        buildBoard()
    }

    override fun onResume() {
        super.onResume()
        MemoStore.onRemoteUpdate = { renderLine() }
        caretVisible = true
        renderLine()
        blinkHandler.removeCallbacks(blinkRunnable)
        blinkHandler.postDelayed(blinkRunnable, 530)
    }

    override fun onPause() {
        super.onPause()
        blinkHandler.removeCallbacks(blinkRunnable)
        MemoStore.onRemoteUpdate = null
        MemoStore.flushNow(this)
    }

    private fun renderLine() {
        val text = MemoStore.text
        val caret = MemoStore.caret.coerceIn(0, text.length)
        val start = if (caret <= 0) 0 else text.lastIndexOf('\n', caret - 1) + 1
        var end = text.indexOf('\n', caret)
        if (end < 0) end = text.length
        val before = text.substring(start, caret)
        val after = text.substring(caret, end)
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

    private fun insert(s: String) {
        val t = MemoStore.text
        val c = MemoStore.caret.coerceIn(0, t.length)
        MemoStore.setLocal(this, t.substring(0, c) + s + t.substring(c), c + s.length)
        if (shift) { shift = false; buildBoard() }
        renderLine()
    }

    private fun backspace() {
        val t = MemoStore.text
        val c = MemoStore.caret.coerceIn(0, t.length)
        if (c <= 0) return
        MemoStore.setLocal(this, t.substring(0, c - 1) + t.substring(c), c - 1)
        renderLine()
    }

    private fun transform() {
        val t = MemoStore.text
        val c = MemoStore.caret.coerceIn(0, t.length)
        if (c <= 0) return
        val nx = DAKU_NEXT[t[c - 1]] ?: return
        MemoStore.setLocal(this, t.substring(0, c - 1) + nx + t.substring(c), c)
        renderLine()
    }

    private fun onAction(act: String) {
        when {
            act == "enter" -> insert("\n")
            act == "space" -> insert(" ")
            act == "left" -> { MemoStore.caret = (MemoStore.caret - 1).coerceAtLeast(0); renderLine() }
            act == "right" -> { MemoStore.caret = (MemoStore.caret + 1).coerceAtMost(MemoStore.text.length); renderLine() }
            act == "daku" -> transform()
            act == "shift" -> { shift = !shift; buildBoard() }
            act == "mode:kana" -> { mode = "kana"; buildBoard() }
            act == "mode:abc" -> { mode = "abc"; buildBoard() }
            act == "mode:num" -> { mode = "num"; buildBoard() }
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
            val out = if (shift) c.uppercaseChar() else c
            KeySpec(out.toString(), "ch:$out")
        }
        val chPlain = { c: Char -> KeySpec(c.toString(), "ch:$c") }
        when (mode) {
            "kana" -> {
                for (r in KANA_ROWS) addRow(r.map { KeySpec(it.toString(), "ch:$it") })
                addRow(listOf(
                    KeySpec("ABC", "mode:abc"), KeySpec("123", "mode:num"),
                    KeySpec("゛小", "daku"), KeySpec("⌫", "back", 1.7f)
                ))
                addRow(listOf(
                    KeySpec("◀", "left"), KeySpec("スペース", "space", 4f),
                    KeySpec("▶", "right"), KeySpec("改行", "enter", 1.7f)
                ))
            }
            "abc" -> {
                addRow("qwertyuiop".map(chAbc))
                addRow("asdfghjkl".map(chAbc))
                addRow(listOf(KeySpec("⇧", "shift", 1.7f, shift)) + "zxcvbnm".map(chAbc) + listOf(KeySpec("⌫", "back", 1.7f)))
                addRow(listOf(
                    KeySpec("あ", "mode:kana"), KeySpec("123", "mode:num"),
                    KeySpec("◀", "left"), KeySpec("スペース", "space", 4f),
                    KeySpec("▶", "right"), KeySpec("改行", "enter", 1.7f)
                ))
            }
            else -> {
                addRow("1234567890".map(chPlain))
                addRow("-/:;()¥&@\"".map(chPlain))
                addRow("。、・？！〜％＃＊".map(chPlain) + listOf(KeySpec("⌫", "back", 1.7f)))
                addRow(listOf(
                    KeySpec("あ", "mode:kana"), KeySpec("ABC", "mode:abc"),
                    KeySpec("◀", "left"), KeySpec("スペース", "space", 4f),
                    KeySpec("▶", "right"), KeySpec("改行", "enter", 1.7f)
                ))
            }
        }
        renderLine()
    }
}

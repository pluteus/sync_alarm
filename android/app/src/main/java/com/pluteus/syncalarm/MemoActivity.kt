package com.pluteus.syncalarm

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.pluteus.syncalarm.databinding.ActivityMemoBinding

/**
 * 共有メモ画面（この端末だけで開閉する）。
 * OSキーボードは出さず、タッチスクロールとピンチでの文字サイズ変更に対応する。
 * 本文は MemoStore 経由で全端末と同期する。
 */
class MemoActivity : AppCompatActivity() {

    companion object {
        private var rotStep = 0 // ツイスト回転の段階（再生成をまたいで保持）
        private var lastOrientation = 0 // 前回の端末向き（回転検知用）
    }
    private lateinit var binding: ActivityMemoBinding
    private var applyingRemote = false
    private var myOpenAt: Long = 0 // 排他利用：この画面を開いた時刻
    private lateinit var scaleDetector: ScaleGestureDetector
    private var lastPhysicalLandscape: Boolean? = null
    private val orientationListener by lazy {
        object : android.view.OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val landscape = orientation in 45..134 || orientation in 225..314
                val prev = lastPhysicalLandscape
                lastPhysicalLandscape = landscape
                // 画面向きロック中は端末を傾けても画面は回らないので、ツイスト回転も解除しない
                if (isRotationLocked()) return
                if (prev == null || prev == landscape) return
                // 端末自体が回転した：ツイスト回転は解除し、端末の向きに任せる
                if (MemoStore.rot != 0) {
                    MemoStore.setRot(this@MemoActivity, 0)
                    applyOrientation()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMemoBinding.inflate(layoutInflater)
        setContentView(binding.root)
        MemoStore.start(this)
        // 端末の持ち方による画面回転があったら、ツイスト回転は0にリセットする
        // （重複するとレイアウト崩れの原因になるため）。
        // ただしツイスト回転自身が起こした画面回転（rotの向きと一致）ではリセットしない
        val orientation = resources.configuration.orientation
        val rotOrientation = when (((MemoStore.rot / 90) % 4 + 4) % 4) {
            1, 3 -> android.content.res.Configuration.ORIENTATION_LANDSCAPE
            2 -> android.content.res.Configuration.ORIENTATION_PORTRAIT
            else -> 0
        }
        if (lastOrientation != 0 && orientation != lastOrientation &&
            MemoStore.rot != 0 && orientation != rotOrientation && !isRotationLocked()
        ) {
            MemoStore.setRot(this, 0)
        }
        lastOrientation = orientation
        myOpenAt = TimeSync.now(this)
        MemoStore.claimScreen(this, "memo")
        MemoStore.refreshFromServer(this) // 引き継ぎ：最新内容とキャレットを取り込む

        binding.memoToKbdBtn.setOnClickListener {
            startActivity(Intent(this, KeyboardActivity::class.java))
            finish()
        }
        binding.memoCopyBtn.setOnClickListener { copyLine() }
        binding.memoCutBtn.setOnClickListener { cutLine() }
        binding.memoPasteBtn.setOnClickListener { pasteAtCaret() }

        val edit = binding.memoEdit
        // 選択範囲の変化を全端末へ同期する
        edit.onSelectionChanged = { s, e ->
            if (!applyingRemote) MemoStore.setSelection(this, s, e)
        }
        edit.showSoftInputOnFocus = false // OSキーボードを出さない（入力はキーボード画面から）
        edit.setHorizontallyScrolling(true) // 折り返さず横スクロール（結果列と行をそろえるため）
        edit.setLineSpacing(0f, 1.7f)
        edit.ruledLines = true // 各行の下端に1px罫線（行番号・結果列と揃える）
        edit.ruledLineColor = ContextCompat.getColor(this, R.color.line)
        edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, MemoStore.fontSp)
        // 行番号・結果列は本文のスクロールに追随させる（列側のタッチスクロールは無効）
        binding.memoResultsScroll.setOnTouchListener { _, _ -> true }
        // 行番号：タップで $n、スワイプで SUM($開始,$終了) を現在のカーソル位置に挿入する
        var gTracking = false
        var gStart = 0
        var gCur = 0
        fun gutterLine(e: MotionEvent): Int {
            val lh = binding.memoEdit.lineHeight
            if (lh <= 0) return 1
            val max = MemoStore.text.split("\n").size
            val line = ((e.y + binding.memoGutterScroll.scrollY - binding.memoGutterCol.paddingTop) / lh).toInt() + 1
            return line.coerceIn(1, max)
        }
        fun highlightGutter() {
            val lo = minOf(gStart, gCur)
            val hi = maxOf(gStart, gCur)
            for (i in 0 until binding.memoGutterCol.childCount) {
                val tv = binding.memoGutterCol.getChildAt(i) as? TextView ?: continue
                val on = gTracking && i + 1 in lo..hi
                // ハイライト時も行下端の1px罫線は残す
                tv.setBackgroundResource(if (on) R.drawable.memo_row_line_hl else R.drawable.memo_row_line)
                tv.setTextColor(ContextCompat.getColor(this, if (on) R.color.accent else R.color.muted))
            }
        }
        binding.memoGutterScroll.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gTracking = true
                    gStart = gutterLine(e)
                    gCur = gStart
                    highlightGutter()
                }
                MotionEvent.ACTION_MOVE -> if (gTracking) {
                    val ln = gutterLine(e)
                    if (ln != gCur) {
                        gCur = ln
                        highlightGutter()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (gTracking) {
                    gTracking = false
                    if (e.actionMasked == MotionEvent.ACTION_UP) {
                        val ins = if (gStart == gCur) "\$" + gStart else "SUM(\$" + gStart + ",\$" + gCur + ")"
                        val c = MemoStore.caret.coerceIn(0, MemoStore.text.length)
                        MemoStore.setLocal(
                            this,
                            MemoStore.text.substring(0, c) + ins + MemoStore.text.substring(c),
                            c + ins.length
                        )
                        refreshFromStore()
                    }
                    highlightGutter()
                }
            }
            true
        }
        edit.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            binding.memoGutterScroll.scrollTo(0, scrollY)
            binding.memoResultsScroll.scrollTo(0, scrollY)
        }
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
                    MemoStore.setZoom(this@MemoActivity, nf / 18f)
                    edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, MemoStore.fontSp)
                    edit.post { rebuildResults() }
                }
                return true
            }
        })
        edit.setOnTouchListener { _, e ->
            scaleDetector.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP) {
                // EditText 側のカーソル配置が終わってから位置を読む
                edit.post { MemoStore.setSelection(this@MemoActivity, edit.selectionStart.coerceAtLeast(0), edit.selectionEnd.coerceAtLeast(0)) }
            }
            false // EditText 本来のスクロール・選択操作は妨げない
        }

        // 結果列の幅：本文との区切り（垂直バー）を左右にドラッグして変更する（端末ごとに保存）
        val density = resources.displayMetrics.density
        binding.memoResultsScroll.layoutParams = binding.memoResultsScroll.layoutParams.apply {
            width = (Prefs.memoResW(this@MemoActivity) * density).toInt()
        }
        var divStartX = 0f
        var divStartW = 0
        binding.memoDivider.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    divStartX = e.rawX
                    divStartW = binding.memoResultsScroll.layoutParams.width
                }
                MotionEvent.ACTION_MOVE -> {
                    val parentW = (binding.memoResultsScroll.parent as? android.view.View)?.width ?: 0
                    val maxW = if (parentW > 0) parentW - (200 * density).toInt() else Int.MAX_VALUE
                    val nw = (divStartW - (e.rawX - divStartX).toInt()).coerceIn((56 * density).toInt(), maxW)
                    binding.memoResultsScroll.layoutParams = binding.memoResultsScroll.layoutParams.apply { width = nw }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    Prefs.setMemoResW(this, binding.memoResultsScroll.layoutParams.width / density)
                }
            }
            true
        }

        // アンドゥ／リドゥと表示形式（小数／切捨／繰上／四捨五入）
        binding.memoUndoBtn.setOnClickListener { MemoStore.undo(this); refreshFromStore() }
        binding.memoRedoBtn.setOnClickListener { MemoStore.redo(this); refreshFromStore() }
        MemoStore.onHistoryChanged = { refreshHistBtns() }
        refreshHistBtns()
        renderModeBtns()
        binding.memoModeBtn.setOnClickListener {
            val modes = listOf("decimal", "floor", "ceil", "round")
            val next = modes[(modes.indexOf(MemoStore.dispMode(this)) + 1) % modes.size]
            MemoStore.setDispMode(this, next)
            renderModeBtns()
            rebuildResults()
        }

        // 行番号列の幅：行番号と本文の区切り（垂直バー）を左右にドラッグして変更する
        run {
            val density = resources.displayMetrics.density
            var startX = 0f
            var startW = 0
            binding.memoGutterDiv.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = e.rawX
                        startW = binding.memoGutterScroll.layoutParams.width
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val parentW = (binding.memoGutterScroll.parent as? android.view.View)?.width ?: 0
                        val maxW = if (parentW > 0) parentW - (260 * density).toInt() else Int.MAX_VALUE
                        val nw = (startW + (e.rawX - startX).toInt()).coerceIn((30 * density).toInt(), maxW)
                        binding.memoGutterScroll.layoutParams = binding.memoGutterScroll.layoutParams.apply { width = nw }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        Prefs.setMemoGutW(this, binding.memoGutterScroll.layoutParams.width / density)
                        true
                    }
                    else -> false
                }
            }
        }

        binding.memoClearBtn.setOnClickListener { MemoStore.setLocal(this, "", 0) }
        binding.memoCloseBtn.setOnClickListener { finish() }
        MemoStore.onSyncState = { msg -> binding.memoSyncState.text = msg }
    }

    /** 端末の画面向きロック（自動回転OFF）かどうか。 */
    private fun isRotationLocked(): Boolean = try {
        Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 1) == 0
    } catch (e: Exception) { false }

    /** ロック中に固定されている向き（USER_ROTATION）をそのまま使う。 */
    private fun lockedOrientation(): Int = when (
        try { Settings.System.getInt(contentResolver, Settings.System.USER_ROTATION, 0) }
        catch (e: Exception) { 0 }
    ) {
        1 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        2 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
        3 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    // ロック設定が表示中に切り替わったら即座に反映する
    private val rotationObserver by lazy {
        object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { applyOrientation() }
        }
    }

    override fun onResume() {
        super.onResume()
        try {
            contentResolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION), false, rotationObserver)
            contentResolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.USER_ROTATION), false, rotationObserver)
        } catch (e: Exception) { }
        applyOrientation()
        clipboard().addPrimaryClipChangedListener(clipListener)
        lastPhysicalLandscape = null
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
        MemoStore.onRemoteUpdate = { refreshFromStore() }
        refreshFromStore()
    }

    // 2本指ツイストで画面を90度回転する
    private val twist = TwistDetector { dir -> rotateScreen(dir) }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        twist.onTouch(ev)
        return super.dispatchTouchEvent(ev)
    }

    private fun rotateScreen(dir: Int) {
        MemoStore.setRot(this, MemoStore.rot + dir * 90)
        applyOrientation()
    }

    private fun applyOrientation() {
        rotStep = ((MemoStore.rot / 90) % 4 + 4) % 4
        requestedOrientation = when (rotStep) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            2 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            3 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            // ツイスト回転していない間は端末の向きに追随する（横持ちで画面回転する）。
            // ただし画面向きロック中は回転を禁止し、ロックされた向きに固定する
            // （FULL_SENSOR はロックを無視して回ってしまうため使わない。
            //   ツイスト回転のときは上の分岐で回転できる）
            else -> if (isRotationLocked()) lockedOrientation()
                    else ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        }
    }

    override fun onPause() {
        try { contentResolver.unregisterContentObserver(rotationObserver) } catch (e: Exception) { }
        clipboard().removePrimaryClipChangedListener(clipListener)
        orientationListener.disable()
        super.onPause()
        MemoStore.onRemoteUpdate = null
        MemoStore.onHistoryChanged = null
        MemoStore.flushNow(this)
    }

    private fun refreshFromStore() {
        if (MemoStore.screenTakenOver("memo", myOpenAt)) { finish(); return } // 他の端末が後から開いた
        val edit = binding.memoEdit
        if (edit.text.toString() != MemoStore.text) {
            applyingRemote = true
            edit.setText(MemoStore.text)
            applyingRemote = false
        }
        edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, MemoStore.fontSp)
        val ss = MemoStore.selStart.coerceIn(0, MemoStore.text.length)
        val se = MemoStore.selEnd.coerceIn(ss, MemoStore.text.length)
        if (edit.selectionStart != ss || edit.selectionEnd != se) {
            applyingRemote = true
            try { edit.setSelection(ss, se) } catch (e: Exception) { /* 範囲外は無視 */ }
            applyingRemote = false
        }
        if (!edit.isFocused) edit.requestFocus() // キャレットを表示する（キーボードは出ない設定済み）
        applyOrientation()
        edit.post { rebuildResults() }
    }

    /** 行番号列と計算結果列を作り直す（数式メモ帳と同じ計算ルール）。 */
    private fun rebuildResults() {
        val edit = binding.memoEdit
        val lh = edit.lineHeight
        if (lh <= 0) return
        val lines = MemoStore.text.split("\n")
        val res = MemoCalc.evaluate(lines)
        val gutter = binding.memoGutterCol
        val results = binding.memoResultsCol
        gutter.removeAllViews()
        results.removeAllViews()
        var sum = 0.0
        var has = false
        for (i in lines.indices) {
            // 行番号・結果は本文とフォント縦サイズ・行間を完全に揃え、上端基準で置く
            // （小さい文字を中央に置くとズーム時にy座標がずれるため）。下端に1px罫線
            val ln = TextView(this).apply {
                text = (i + 1).toString()
                height = lh
                gravity = Gravity.END
                setBackgroundResource(R.drawable.memo_row_line)
                setTextColor(ContextCompat.getColor(this@MemoActivity, R.color.muted))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, MemoStore.fontSp)
                includeFontPadding = false
            }
            gutter.addView(ln)
            val cell = TextView(this).apply {
                height = lh
                gravity = Gravity.END
                setBackgroundResource(R.drawable.memo_row_line)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, MemoStore.fontSp)
                includeFontPadding = false
                maxLines = 1
                when (val r = res[i]) {
                    is MemoCalc.R.Num -> {
                        text = MemoCalc.fmtN(r.v, MemoStore.dispMode(this@MemoActivity))
                        setTextColor(ContextCompat.getColor(this@MemoActivity, R.color.accent))
                        sum += r.v
                        has = true
                    }
                    is MemoCalc.R.Err -> {
                        text = "ERR"
                        setTextColor(ContextCompat.getColor(this@MemoActivity, R.color.danger))
                    }
                    else -> text = ""
                }
            }
            results.addView(cell)
        }
        // 行番号列は、最大の行番号が収まる幅に自動で合わせる（手動で広げた幅よりは狭くしない）
        val digits = lines.size.toString().length
        val gPaint = android.graphics.Paint().apply {
            textSize = MemoStore.fontSp * resources.displayMetrics.scaledDensity
            typeface = binding.memoEdit.typeface
        }
        val needW = gPaint.measureText("9".repeat(digits)).toInt() + (18 * resources.displayMetrics.density).toInt()
        val manW = (Prefs.memoGutW(this) * resources.displayMetrics.density).toInt()
        val gw = maxOf(needW, manW, (30 * resources.displayMetrics.density).toInt())
        binding.memoGutterScroll.layoutParams = binding.memoGutterScroll.layoutParams.apply { width = gw }
        autoFitResultsWidth(res)
        binding.memoGutterScroll.scrollTo(0, edit.scrollY)
        binding.memoResultsScroll.scrollTo(0, edit.scrollY)
    }

    private fun refreshHistBtns() {
        binding.memoUndoBtn.isEnabled = MemoStore.canUndo()
        binding.memoRedoBtn.isEnabled = MemoStore.canRedo()
        binding.memoUndoBtn.alpha = if (MemoStore.canUndo()) 1f else 0.38f
        binding.memoRedoBtn.alpha = if (MemoStore.canRedo()) 1f else 0.38f
    }

    private fun renderModeBtns() {
        // 表示形式トグル：現在のモード名を表示し、タップで順に切り替わる
        binding.memoModeBtn.text = when (MemoStore.dispMode(this)) {
            "floor" -> "切捨"
            "ceil" -> "繰上"
            "round" -> "四捨五入"
            else -> "小数"
        }
    }

    /** 計算結果の「小数点より上」が列幅に収まるよう、必要なら結果列を広げる（自動では縮めない）。 */
    private fun autoFitResultsWidth(res: List<MemoCalc.R>) {
        val density = resources.displayMetrics.density
        val paint = android.graphics.Paint().apply {
            textSize = MemoStore.fontSp * resources.displayMetrics.scaledDensity
            typeface = binding.memoEdit.typeface
        }
        var maxW = 0f
        for (r in res) {
            val t = when (r) {
                is MemoCalc.R.Num -> MemoCalc.fmtN(r.v, MemoStore.dispMode(this@MemoActivity)).split(".")[0]
                is MemoCalc.R.Err -> "ERR"
                else -> null
            } ?: continue
            val w = paint.measureText(t)
            if (w > maxW) maxW = w
        }
        if (maxW <= 0f) return
        val needed = maxW.toInt() + (22 * density).toInt() // 列の左右padding 16dp + 枠 + 余裕
        val cur = binding.memoResultsScroll.layoutParams.width
        if (needed <= cur) return
        val parentW = (binding.memoResultsScroll.parent as? android.view.View)?.width ?: 0
        val maxAllowed = if (parentW > 0) parentW - (200 * density).toInt() else Int.MAX_VALUE
        val nw = minOf(needed, maxAllowed)
        if (nw > cur) {
            binding.memoResultsScroll.layoutParams = binding.memoResultsScroll.layoutParams.apply { width = nw }
            Prefs.setMemoResW(this, nw / density)
        }
    }

    // ---- 行単位のコピー／切り取り／貼り付け（キーボード画面と共通の操作） ----
    private fun memoLineRange(): Pair<Int, Int> {
        val text = MemoStore.text
        val caret = MemoStore.caret.coerceIn(0, text.length)
        val start = if (caret <= 0) 0 else text.lastIndexOf('\n', caret - 1) + 1
        var end = text.indexOf('\n', caret)
        if (end < 0) end = text.length
        return start to end
    }

    private fun clipboard() = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    // OSの長押しメニュー等でコピーした文字列も同期クリップボードへ取り込む
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        val clip = clipboard().primaryClip ?: return@OnPrimaryClipChangedListener
        if (clip.itemCount == 0) return@OnPrimaryClipChangedListener
        val s = clip.getItemAt(0).coerceToText(this)?.toString() ?: return@OnPrimaryClipChangedListener
        if (s.isNotEmpty() && s != MemoStore.clip) MemoStore.writeClip(this, s)
    }


    private fun copyLine() {
        val r = memoLineRange()
        val s = MemoStore.text.substring(r.first, r.second)
        clipboard().setPrimaryClip(ClipData.newPlainText("memo", s))
        MemoStore.writeClip(this, s) // 同期クリップボードにも書く
    }

    private fun cutLine() {
        val r = memoLineRange()
        val s = MemoStore.text.substring(r.first, r.second)
        clipboard().setPrimaryClip(ClipData.newPlainText("memo", s))
        MemoStore.writeClip(this, s) // 同期クリップボードにも書く
        MemoStore.setLocal(this, MemoStore.text.substring(0, r.first) + MemoStore.text.substring(r.second), r.first)
        refreshFromStore()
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
            val t = MemoStore.text
            val c = MemoStore.caret.coerceIn(0, t.length)
            MemoStore.setLocal(this, t.substring(0, c) + text + t.substring(c), c + text.length)
            refreshFromStore()
        }
    }
}

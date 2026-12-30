package com.pluteus.syncalarm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatEditText

/** 選択範囲の変化を通知できる EditText（共有メモ／共有キーボードの選択範囲同期用）。 */
class SelEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatEditText(context, attrs) {

    var onSelectionChanged: ((Int, Int) -> Unit)? = null

    /** 各行の下端に1pxの水平罫線を引く（共有メモ用。行番号・計算結果列の罫線と揃える）。 */
    var ruledLines: Boolean = false
    var ruledLineColor: Int = 0
    private val ruledPaint = Paint()

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        onSelectionChanged?.invoke(selStart, selEnd)
    }

    override fun onDraw(canvas: Canvas) {
        if (ruledLines) {
            val lh = lineHeight
            if (lh > 0) {
                ruledPaint.color = ruledLineColor
                ruledPaint.strokeWidth = 1f // 1px
                // 行の下端 = paddingTop + (行+1)*lh - 1。スクロール量で割った余りから
                // 最初の罫線位置を決めるので、スクロールしても本文の行と一緒に動く
                var y = paddingTop - 1 - (scrollY % lh)
                if (y < 0) y += lh
                while (y < height) {
                    canvas.drawLine(0f, y + 0.5f, width.toFloat(), y + 0.5f, ruledPaint)
                    y += lh
                }
            }
        }
        super.onDraw(canvas)
    }
}

package com.pluteus.syncalarm

import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.atan2

/** 2本指ツイスト（ひねり）を検出する。累積角度が閾値を超えたら onTwist(±1) を呼ぶ。 */
class TwistDetector(private val onTwist: (Int) -> Unit) {
    private var baseAngle: Double? = null
    private var acc = 0.0

    fun onTouch(ev: MotionEvent) {
        if (ev.pointerCount == 2) {
            val a = atan2((ev.getY(1) - ev.getY(0)).toDouble(), (ev.getX(1) - ev.getX(0)).toDouble())
            val b = baseAngle
            if (b == null) {
                baseAngle = a
            } else {
                var d = a - b
                while (d > Math.PI) d -= 2 * Math.PI
                while (d < -Math.PI) d += 2 * Math.PI
                acc += d
                baseAngle = a
                if (abs(acc) > 0.85) {
                    onTwist(if (acc > 0) 1 else -1)
                    acc = 0.0
                }
            }
        } else {
            baseAngle = null
        }
    }
}

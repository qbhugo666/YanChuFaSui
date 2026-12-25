package com.voicecontrol.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.View

/** 只显示最近收到的真实电平。静音回落到圆点后不再定时唤醒。 */
class WaveView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val motion = CapsuleWave()
    @Volatile private var listening = false
    @Volatile private var visible = false
    @Volatile private var level = 0f
    @Volatile private var sampledAt = -1L

    /** 从收音线程送入，不排队保存历史音量，绘制跟随屏幕刷新。 */
    fun offer(value: Float) {
        if (!listening || !visible) return
        level = value
        sampledAt = SystemClock.uptimeMillis()
        postInvalidateOnAnimation()
    }

    fun setListening(active: Boolean) {
        if (listening == active) return
        listening = active
        if (!active) reset()
        invalidate()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        if (!isVisible) reset() else if (listening) invalidate()
    }

    private fun reset() {
        sampledAt = -1L
        level = 0f
        motion.reset()
    }

    override fun onDraw(canvas: Canvas) {
        if (!listening || !visible) return
        val stamp = sampledAt
        val moving = motion.advance(SystemClock.uptimeMillis(), level, stamp)
        val slot = width.toFloat() / motion.bars.size
        // 原胶囊内的 30 × 22 dp，九条圆头线宽约 1.8 dp，满幅上下各留 1.3 dp。
        val diameter = slot * .54f
        val radius = diameter / 2f
        val range = height * .88f - diameter
        for (i in motion.bars.indices) {
            val h = diameter + range * motion.bars[i]
            val x = (i + .5f) * slot
            canvas.drawRoundRect(x - radius, (height - h) / 2f, x + radius, (height + h) / 2f,
                radius, radius, paint)
        }
        if (moving) postInvalidateOnAnimation()
    }
}

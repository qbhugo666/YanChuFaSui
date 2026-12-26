package com.voicecontrol.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import java.util.concurrent.atomic.AtomicBoolean

/** 只显示最近收到的真实电平。静音回落到圆点后不再定时唤醒。 */
class WaveView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val motion = CapsuleWave()
    internal val spread: Float get() = motion.spread
    internal var onSpreadChanged: (() -> Unit)? = null
    private val frameQueued = AtomicBoolean()
    @Volatile private var listening = false
    @Volatile private var visible = false
    @Volatile private var level = 0f
    @Volatile private var sampledAt = -1L

    // 在本帧绘制前同步底板、麦克风和声波。每帧至多安排一次，不在 onDraw 中改父视图。
    private val frame = Runnable {
        frameQueued.set(false)
        if (!listening || !visible) return@Runnable
        val stamp = sampledAt
        val before = spread
        val moving = motion.advance(SystemClock.uptimeMillis(), level, stamp)
        if (before != spread) onSpreadChanged?.invoke()
        invalidate()
        if (moving) requestFrame()
    }

    private fun requestFrame() {
        if (frameQueued.compareAndSet(false, true)) postOnAnimation(frame)
    }

    /** 从收音线程送入，不排队保存历史音量，绘制跟随屏幕刷新。 */
    fun offer(value: Float) {
        if (!listening || !visible) return
        level = value
        sampledAt = SystemClock.uptimeMillis()
        requestFrame()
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
        removeCallbacks(frame)
        frameQueued.set(false)
        sampledAt = -1L
        level = 0f
        val before = spread
        motion.reset()
        if (before != 0f) onSpreadChanged?.invoke()
    }

    override fun onDraw(canvas: Canvas) {
        if (!listening || !visible) return
        val slot = width.toFloat() / motion.bars.size
        val center = motion.bars.size / 2
        // 五个静音点略宽。展开时保留原来的满幅高度和上下留白。
        val diameter = slot * (.62f - .08f * spread)
        for (i in motion.bars.indices) {
            val weight = motion.presence(i)
            if (weight == 0f) continue
            paint.alpha = (255f * weight + .5f).toInt()
            val radius = diameter * (.30f + .20f * weight)
            val h = 2f * radius + (height * .88f - diameter) * motion.bars[i] * weight
            val x = width * .5f + (i - center) * slot * (1f - (1f - weight) * .08f)
            canvas.drawRoundRect(x - radius, (height - h) / 2f, x + radius, (height + h) / 2f,
                radius, radius, paint)
        }
    }
}

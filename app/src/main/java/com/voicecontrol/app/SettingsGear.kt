package com.voicecontrol.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView

/** 六齿图案转半齿就停。只移动图案，48dp 的触摸范围不随旋转改变。 */
class SettingsGear(context: Context, attrs: AttributeSet) : ImageView(context, attrs) {
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG)
    private var progress = 0f
    private var held = false
    private var opening = false
    private var turn: ValueAnimator? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val color = context.getColor(R.color.neu_lo)
        shadow.shader = RadialGradient(w * .5f, h * .54f, minOf(w, h) * .46f,
            color, color and 0x00FFFFFF, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        if (progress == 0f) {
            super.onDraw(canvas)
            return
        }
        shadow.alpha = (150 * progress).toInt()
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), shadow)
        canvas.save()
        if (motionEnabled()) {
            val scale = 1f - .055f * progress
            canvas.scale(scale, scale, width / 2f, height / 2f)
            canvas.rotate(30f * progress, width / 2f, height / 2f)
        }
        super.onDraw(canvas)
        canvas.restore()
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        if (!isLaidOut || opening || held == isPressed) return
        held = isPressed
        if (held) moveTo(1f, 240L) else moveTo(0f, 175L)
    }

    // 只有系统确认的点击才导航。短按补完剩余角度，长按松手直接进入。
    fun open(action: () -> Unit) {
        if (opening) return
        opening = true
        moveTo(1f, (120 * (1f - progress)).toLong()) {
            opening = false
            if (isAttachedToWindow && isShown) action()
        }
    }

    private fun moveTo(target: Float, millis: Long, finish: (() -> Unit)? = null) {
        cancelTurn()
        if (!motionEnabled() || millis <= 0L || progress == target) {
            progress = target
            invalidate()
            finish?.invoke()
            return
        }
        val next = ValueAnimator.ofFloat(progress, target)
        turn = next
        next.duration = millis
        next.interpolator = DecelerateInterpolator(1.45f)
        next.addUpdateListener {
            progress = it.animatedValue as Float
            invalidate()
        }
        next.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                turn = null
                finish?.invoke()
            }
        })
        next.start()
    }

    private fun cancelTurn() {
        // cancel 也会触发 onAnimationEnd，先解绑以免离开页面后仍打开设置。
        turn?.removeAllListeners()
        turn?.cancel()
        turn = null
    }

    fun resetMotion() {
        cancelTurn()
        opening = false
        held = false
        progress = 0f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        resetMotion()
        super.onDetachedFromWindow()
    }
}

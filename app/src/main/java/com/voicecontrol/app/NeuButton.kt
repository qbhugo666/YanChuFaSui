package com.voicecontrol.app

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.widget.TextView

/** 有实际轮廓的操作键，字体跟随系统。触控、焦点和无障碍点击都交给原生控件。 */
class NeuButton(context: Context, attrs: AttributeSet) : TextView(context, attrs) {
    private val dp = resources.displayMetrics.density
    // 已有独立按压背景的键（首页结束）不再叠一层凸面或分配阴影位图。
    private val surface = if (background != null) null else NeuSurface(
        this, 14f * dp, 5f * dp, 2f * dp, tactile = true
    )

    override fun getAccessibilityClassName(): CharSequence = android.widget.Button::class.java.name

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        surface?.resize(w, h)
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        if (isLaidOut) surface?.press(isPressed)
    }

    override fun onDraw(canvas: Canvas) {
        val surface = surface ?: return super.onDraw(canvas)
        surface.draw(canvas)
        canvas.save()
        canvas.translate(0f, dp * surface.depth)
        super.onDraw(canvas)
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        surface?.reset()
        super.onDetachedFromWindow()
    }
}

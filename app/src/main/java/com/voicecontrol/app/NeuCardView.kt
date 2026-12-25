package com.voicecontrol.app

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.LinearLayout

/** 普通分组使用浅色边缘和短投影。只有聆听卡随按压改变深度。 */
class NeuCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {
    private val density = resources.displayMetrics.density
    private val tactile: Boolean
    private val surface: NeuSurface
    private var tracking = false

    init {
        val a = context.obtainStyledAttributes(attrs, R.styleable.NeuCardView)
        val blur = a.getDimension(R.styleable.NeuCardView_neuBlur, 10 * density)
        tactile = a.getBoolean(R.styleable.NeuCardView_neuTactile, false)
        surface = NeuSurface(
            this, a.getDimension(R.styleable.NeuCardView_neuCornerRadius, 19 * density),
            blur, a.getDimension(R.styleable.NeuCardView_neuOffset, blur / 2f),
            tactile = tactile
        )
        a.recycle()
        setWillNotDraw(false)
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        // 阴影必须留在视图边界内，避免圆角外沿被系统切掉。
        val ext = surface.inset
        setPadding(paddingLeft + ext, paddingTop + ext, paddingRight + ext, paddingBottom + ext)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        surface.resize(w, h)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!tactile) return super.dispatchTouchEvent(event)
        val edge = surface.inset
        val inside = event.x >= edge && event.x < width - edge && event.y >= edge && event.y < height - edge
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            tracking = inside && isEnabled
            if (tracking) surface.press(true)
        }
        val tracked = tracking
        // 子控件照常接收事件。按在聆听卡空白处只有触感，不产生“结束”的点击。
        val handled = super.dispatchTouchEvent(event)
        if (tracking && (!inside || event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN)) {
            tracking = false
            surface.press(false)
        }
        return handled || tracked
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        if (isLaidOut && !tracking) surface.press(isPressed)
    }

    override fun onDraw(canvas: Canvas) = surface.draw(canvas)

    override fun dispatchDraw(canvas: Canvas) {
        val pressure = surface.depth
        if (!tactile || pressure == 0f) {
            super.dispatchDraw(canvas)
            return
        }
        canvas.save()
        val scale = 1f - .012f * pressure
        canvas.translate(0f, density * 1.3f * pressure)
        canvas.scale(scale, scale, width / 2f, height / 2f)
        super.dispatchDraw(canvas)
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        tracking = false
        surface.reset()
        super.onDetachedFromWindow()
    }
}

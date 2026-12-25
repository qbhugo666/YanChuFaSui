package com.voicecontrol.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator

/**
 * 品牌 Logo 大圆（主页英雄卡/关于页/聆听状态卡）。
 *
 * 唯一标准见 LOGO_STANDARD.md：蓝色正圆（品牌蓝 #246BFE，规范图印制值）+
 * 从设计规范图原样抠取的白色图形资产（ic_logo_glyph_white.png，含圆点+实心箭头）。
 * 图形宽 = 圆直径的 56.7%（规范图深色方块实测 93/164，与印刷值 56% 一致），水平垂直居中。
 *
 * 教训（2026-09-11）：不要用手绘几何翻译 logo——圆点/箭头形态始终画不像（用户两次点名）。
 * 图形一律用设计图抠出的位图资产，改 logo = 重新抠图替换资产，不在代码里画形。
 *
 * 等待水波（v0.55.6 引入，v0.55.9 改挂父卡片 overlay）：
 * 点「开始控制」后 [startWaitingRipple] 起两圈相位错开的涟漪从圆边向外荡开渐隐
 * （水纹=正在等待启动）；会话建立后调用方 [stopWaitingRipple] 停。
 * 2026-09-17 用户实测纠偏：涟漪曾画在本 View 自己的画布上——硬件加速下每个 View 的
 * 绘制天生裁剪在自己的矩形边界内（clipChildren=false 只放行父级裁剪，管不到这一层），
 * 涟漪四边中点被切平（用户截图「上面一段被切断」，真机逐像素取证实锤）。
 * 改为画到直接父容器（hero_idle 卡片，尺寸足够容纳全环）的 ViewOverlay 上：
 * overlay 由父容器整体绘制，无小方框裁剪，布局零改动。
 */
class LogoCircleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    // 三个位置共享同一轮廓和比例，不在品牌图形外再套一层凹槽。
    private var stamp: Bitmap? = null

    // 水波涟漪：Drawable 挂在父容器 overlay 上（null=静止）；animator 只负责推进相位并驱动重绘
    private var rippleDrawable: WaitingRippleDrawable? = null
    private var rippleAnimator: ValueAnimator? = null

    /** 启动等待水波：两圈相位错开的涟漪循环荡开（已在跑则忽略） */
    fun startWaitingRipple() {
        if (rippleAnimator?.isRunning == true || !motionEnabled()) return
        val parent = parent as? ViewGroup ?: return
        val host = WaitingRippleDrawable(this, parent)
        rippleDrawable = host
        parent.overlay.add(host)
        rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600L
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                host.phase = it.animatedValue as Float
                // 直接重绘父卡片：overlay drawable 的 invalidateSelf 回调链在部分
                // 机型/路径上不触发宿主重绘（2026-09-17 真机探针实锤 draw 零调用）
                parent.invalidate()
            }
            start()
        }
    }

    /** 停水波（会话建立/离开启动链） */
    fun stopWaitingRipple() {
        rippleAnimator?.cancel()
        rippleAnimator = null
        (parent as? ViewGroup)?.overlay?.let { overlay ->
            rippleDrawable?.let { overlay.remove(it) }
        }
        rippleDrawable = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val d = minOf(w, h).toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val diameter = d * .8f
        val about = id == R.id.about_logo
        // 光影只在尺寸改变时生成一次，按住、等待和切换状态时直接复用。
        val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        ink.color = 0xFF246BFE.toInt()
        ink.setShadowLayer(d * .049f, 0f, d * .026f, if (about) 0x21073588 else 0x41073588)
        canvas.drawCircle(cx, cy, diameter / 2f, ink)
        ink.clearShadowLayer()

        val glyph = BitmapFactory.decodeResource(resources, R.drawable.ic_logo_glyph_white)
        val gw = diameter * .567f
        val gh = gw * glyph.height / glyph.width
        val bounds = RectF(cx - gw / 2, cy - gh / 2, cx + gw / 2, cy + gh / 2)
        // 白色图形本身留下极浅的下沿，不改变原图的轮廓和颜色。
        ink.colorFilter = PorterDuffColorFilter(if (about) 0x33052675 else 0x58052675, PorterDuff.Mode.SRC_IN)
        canvas.save()
        canvas.translate(0f, d * .008f)
        canvas.drawBitmap(glyph, null, bounds, ink)
        canvas.restore()
        ink.colorFilter = null
        canvas.drawBitmap(glyph, null, bounds, ink)
        stamp = image
    }

    override fun onDraw(canvas: Canvas) {
        stamp?.let { canvas.drawBitmap(it, 0f, 0f, null) }
    }

    override fun onDetachedFromWindow() {
        stopWaitingRipple()
        super.onDetachedFromWindow()
    }
}

/**
 * 等待水波画笔：画在父卡片 overlay 上，坐标 = logo 圆心在父容器里的位置。
 * 2026-09-17 拆出本类：View 自绘被裁剪在自己边界内，父卡片尺寸足够容纳全环。
 */
private class WaitingRippleDrawable(
    private val logo: LogoCircleView,
    private val host: ViewGroup
) : Drawable() {

    var phase: Float = 0f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF246BFE.toInt()
        style = Paint.Style.STROKE
    }
    private val boundsScratch = Rect()

    /** logo 圆心（父容器坐标）与直径。每次绘制现算，宿主布局变化自动跟随 */
    override fun draw(canvas: Canvas) {
        // overlay 要求 Drawable 有合法 bounds 才会触发宿主重绘；跟随父卡片尺寸
        if (bounds.width() != host.width || bounds.height() != host.height) {
            boundsScratch.set(0, 0, host.width, host.height)
            bounds = boundsScratch
        }
        val d = logo.width.toFloat()
        val cx = logo.x + d / 2f
        val cy = logo.y + logo.height / 2f
        val base = d * .4f
        val reach = d * .28f
        // 水波：两圈相位错开（半周期差），从圆边向外荡、线宽随扩散变细、渐隐。
        for (wave in 0..1) {
            val p = (phase + wave * 0.5f) % 1f
            val alpha = ((1f - p) * 130).toInt()
            if (alpha <= 0) continue
            paint.alpha = alpha
            paint.strokeWidth = 2f + (1f - p) * d * 0.045f
            canvas.drawCircle(cx, cy, base + p * reach, paint)
        }
    }

    override fun setAlpha(alpha: Int) {}   // 透明度由涟漪自身相位控制，外部 alpha 不支持
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

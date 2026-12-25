package com.voicecontrol.app

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.ceil

/**
 * 同一光源下的凸面与凹面。仅在尺寸变化时烘焙小块阴影，
 * 按下时外投影收拢、内壁出现；文字留在原视图，不参与阴影计算。
 */
internal class NeuSurface(
    private val owner: View,
    private val radius: Float,
    private val blur: Float,
    private val offset: Float,
    private val tactile: Boolean
) {
    private val dp = owner.resources.displayMetrics.density
    // 普通分组和按压面各有一套固定配色。新增页面无需再逐项选择光影。
    private val face = owner.context.getColor(if (tactile) R.color.neu_bg else R.color.panel_face)
    private val light = owner.context.getColor(if (tactile) R.color.neu_hi else R.color.panel_edge)
    private val shade = owner.context.getColor(if (tactile) R.color.neu_lo else R.color.panel_shadow)
    val inset = ceil(blur + offset + dp).toInt()
    private val source = Rect()
    private val target = Rect()
    private val blitPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var raised: Bitmap? = null
    private var recessed: Bitmap? = null
    private var pressed = false
    private var animator: ValueAnimator? = null
    var depth = 0f
        private set

    fun resize(width: Int, height: Int) {
        val limit = 2 * ceil(inset + radius + 2 * blur + offset).toInt() + 2
        val w = minOf(width, limit)
        val h = minOf(height, limit)
        if (w <= inset * 2 || h <= inset * 2) return
        if (raised?.width == w && raised?.height == h) return
        val i = inset.toFloat()
        val rect = RectF(i, i, w - i, h - i)
        val r = minOf(radius, rect.width() / 2, rect.height() / 2)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        raised = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { image ->
            val canvas = Canvas(image)
            paint.color = face
            // 普通分组只绘制贴地影与上沿反光，仍复用原来的切片和内容边距。
            if (!tactile) {
                paint.setShadowLayer(3f * dp, 0f, 1.5f * dp, shade)
                canvas.drawRoundRect(rect, r, r, paint)
                paint.clearShadowLayer()
                paint.color = light
                canvas.drawRoundRect(rect, r, r, paint)
                rect.top += .8f * dp
                paint.color = face
                canvas.drawRoundRect(rect, r, r, paint)
                return@also
            }
            val spread = blur * .66f
            val distance = offset * .73f
            paint.setShadowLayer(spread, distance, offset, alpha(shade, 143))
            canvas.drawRoundRect(rect, r, r, paint)
            paint.setShadowLayer(spread, -distance, -distance, alpha(light, 158))
            canvas.drawRoundRect(rect, r, r, paint)
            // 缩窄贴地的接触影，避免只剩宽而均匀的光晕。
            paint.setShadowLayer(blur * .33f, 0f, offset * .56f, alpha(shade, 76))
            canvas.drawRoundRect(rect, r, r, paint)
            paint.clearShadowLayer()
            paint.shader = LinearGradient(i, i, w * .45f, h - i,
                owner.context.getColor(R.color.session_top), owner.context.getColor(R.color.session_bottom),
                Shader.TileMode.CLAMP)
            canvas.drawRoundRect(rect, r, r, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = .65f * dp
            paint.shader = LinearGradient(i, i, w - i, h - i,
                alpha(owner.context.getColor(R.color.neu_rim_hi), 102),
                alpha(shade, 40), Shader.TileMode.CLAMP)
            canvas.drawRoundRect(rect, r, r, paint)
        }
        if (!tactile) return
        recessed = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { image ->
            val canvas = Canvas(image)
            val inner = Path().apply { addRoundRect(rect, r, r, Path.Direction.CW) }
            val wall = Path().apply {
                fillType = Path.FillType.EVEN_ODD
                addRect(-i, -i, w + i, h + i, Path.Direction.CW)
                addPath(inner)
            }
            paint.style = Paint.Style.FILL
            paint.shader = null
            paint.color = face
            canvas.drawPath(inner, paint)
            canvas.clipPath(inner)
            paint.color = alpha(shade, 37)
            canvas.drawPath(inner, paint)
            // 孔壁投影只能落在内侧：左上压暗，右下反光。
            paint.maskFilter = BlurMaskFilter(blur * .74f, BlurMaskFilter.Blur.NORMAL)
            canvas.translate(offset, offset)
            paint.color = alpha(shade, 216)
            canvas.drawPath(wall, paint)
            canvas.translate(-2 * offset, -2 * offset)
            paint.color = alpha(owner.context.getColor(R.color.neu_rim_hi), 173)
            canvas.drawPath(wall, paint)
        }
    }

    fun press(down: Boolean) {
        if (pressed == down) return
        pressed = down
        val to = if (down) 1f else 0f
        animator?.cancel()
        if (!tactile || !motionEnabled() || !owner.isShown) {
            depth = to
            owner.invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(depth, to).apply {
            duration = if (down) 115L else 215L
            interpolator = DecelerateInterpolator(1.65f)
            addUpdateListener {
                depth = it.animatedValue as Float
                owner.invalidate()
            }
            start()
        }
    }

    fun reset() {
        animator?.cancel()
        animator = null
        pressed = false
        depth = 0f
    }

    fun draw(canvas: Canvas) {
        val front = raised ?: return
        val back = recessed
        if (back == null) {
            if (pressed) {
                canvas.save()
                canvas.scale(-1f, -1f, owner.width / 2f, owner.height / 2f)
            }
            drawTile(canvas, front, 255)
            if (pressed) canvas.restore()
            return
        }
        val pressure = (depth * 255).toInt()
        if (pressure < 255) drawTile(canvas, front, 255 - pressure)
        if (pressure > 0) drawTile(canvas, back, pressure)
    }

    private fun alpha(color: Int, value: Int) = (color and 0xffffff) or (value shl 24)

    private fun drawTile(canvas: Canvas, bitmap: Bitmap, opacity: Int) {
        blitPaint.alpha = opacity
        val width = owner.width
        val height = owner.height
        val x = if (width == bitmap.width) 0 else (bitmap.width - 2) / 2
        val y = if (height == bitmap.height) 0 else (bitmap.height - 2) / 2
        for (row in -1..1) {
            if (y == 0 && row != 0) continue
            for (col in -1..1) {
                if (x == 0 && col != 0) continue
                slice(source, col, row, x, y, bitmap.width, bitmap.height)
                slice(target, col, row, x, y, width, height)
                canvas.drawBitmap(bitmap, source, target, blitPaint)
            }
        }
    }

    private fun slice(out: Rect, col: Int, row: Int, x: Int, y: Int, w: Int, h: Int) {
        out.set(
            when (col) { -1 -> 0; 0 -> x; else -> w - x },
            when (row) { -1 -> 0; 0 -> y; else -> h - y },
            when (col) { -1 -> x; 0 -> w - x; else -> w },
            when (row) { -1 -> y; 0 -> h - y; else -> h }
        )
    }
}

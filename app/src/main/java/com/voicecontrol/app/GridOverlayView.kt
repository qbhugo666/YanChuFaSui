package com.voicecontrol.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View

/** 触摸穿透。大格让出中心，小格在原位缩小数字。 */
internal class GridOverlayView @JvmOverloads constructor(
    context: Context,
    private var page: VoiceGrid.Page = VoiceGrid.Page(),
) : View(context) {
    private val dp = resources.displayMetrics.density
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x69212932
        style = Paint.Style.STROKE
    }
    private val light = Paint(edge).apply {
        color = 0xD9FFFFFF.toInt()
    }
    private val lines = arrayOf(edge, light)
    private val tag = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD6202329.toInt() }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val outline = Paint(text).apply {
        color = 0xF01C1C1E.toInt()
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private var grid = GridDrawing(page, width, height, dp)
    private var drawn: VoiceGrid.Page? = null
    val pointOnly get() = width > 0 && height > 0 && !grid.showNumbers

    fun show(next: VoiceGrid.Page) {
        page = next
        grid = GridDrawing(next, width, height, dp)
        drawn = null
        invalidate()
    }

    fun target(expected: VoiceGrid.Page, number: Int?): VoiceGrid.Region? {
        if (!isAttachedToWindow || width <= 0 || height <= 0 || drawn !== expected) return null
        return grid.target(number)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        grid = GridDrawing(page, w, h, dp)
        drawn = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        edge.strokeWidth = minOf(1.35f * dp, grid.side * .1f).coerceAtLeast(1.5f)
        light.strokeWidth = (edge.strokeWidth * .48f).coerceAtLeast(1f)
        canvas.drawColor(0x0C000000)
        for (paint in lines) {
            canvas.drawRect(grid.left, grid.top, grid.right, grid.bottom, paint)
            if (grid.side < 4f) continue
            for (i in 1 until page.shape.columns) {
                val x = grid.left + i * grid.cellWidth
                canvas.drawLine(x, grid.top, x, grid.bottom, paint)
            }
            for (i in 1 until page.shape.rows) {
                val y = grid.top + i * grid.cellHeight
                canvas.drawLine(grid.left, y, grid.right, y, paint)
            }
        }

        text.textSize = grid.textSize
        outline.textSize = text.textSize
        outline.strokeWidth = (text.textSize * .15f).coerceAtLeast(1f)
        val half = grid.half
        val baseline = -(text.ascent() + text.descent()) * .5f
        grid.forEachLabel { n, x, y, cx, cy ->
            val label = n.toString()
            if (grid.compact) {
                canvas.drawText(label, x, y + baseline, outline)
            } else {
                canvas.drawRoundRect(x-half, y-half, x+half, y+half, half*.53f, half*.53f, tag)
            }
            canvas.drawText(label, x, y + baseline, text)
            if (grid.corner) drawPoint(canvas, cx, cy)
        }
        if (!grid.showNumbers) drawPoint(canvas, page.area.x * width, page.area.y * height)
        drawn = page
    }

    private fun drawPoint(canvas: Canvas, x: Float, y: Float) {
        for (paint in lines) canvas.drawCircle(x, y, 1.55f * dp, paint)
    }
}

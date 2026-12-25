package com.voicecontrol.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager

/** 实际落点与手势同源。不接触摸、不抢焦点，光圈结束后即移除。 */
internal class LabPointer(context: Context) : View(context) {
    private var startPoint: Pair<Float,Float> = Pair(0f,0f)
    private var endPoint: Pair<Float,Float> = startPoint
    private val dp = resources.displayMetrics.density
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val origin = IntArray(2)

    override fun onDraw(canvas: Canvas) {
        getLocationOnScreen(origin)
        canvas.translate(-origin[0].toFloat(),-origin[1].toFloat())
        fun trace(color: Int, thickness: Float) {
            brush.color = color
            brush.strokeWidth = thickness * dp
            if (startPoint != endPoint) {
                canvas.drawCircle(startPoint.first,startPoint.second,5*dp,brush)
                canvas.drawLine(startPoint.first,startPoint.second,endPoint.first,endPoint.second,brush)
            }
            canvas.drawCircle(endPoint.first,endPoint.second,15*dp,brush)
        }
        trace(Color.WHITE,5f)
        trace(0xff1c66e5.toInt(),2.5f)
    }

    companion object {
        fun show(context: Context, start: Pair<Float,Float>, end: Pair<Float,Float>, ms: Long): Boolean =
            runCatching {
                val wm = context.getSystemService(WindowManager::class.java)
                val ring = LabPointer(context).apply {
                    startPoint = start
                    endPoint = end
                }
                ring.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                )
                wm.addView(ring,params)
                Handler(Looper.getMainLooper()).postDelayed({
                    runCatching { wm.removeViewImmediate(ring) }
                },ms)
                ring.animate().alpha(0f).setStartDelay(ms-260L).setDuration(220L).start()
                true
            }.getOrDefault(false)
    }
}

package com.voicecontrol.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.graphics.text.LineBreaker
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** 顶部胶囊。声波与结果共用位置，窗口始终不接管触摸。 */
class IslandBar(private val context: Context, private val restoreStatus: () -> Unit) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val feedback = CapsuleFeedback()
    private var active = false
    private var disposed = false

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density + 0.5f).toInt()

    val root: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
    }

    private val pillView: CapsuleRow
    private val pillText: TextView
    internal companion object { const val WINDOW_TITLE = "言出法随 · 聆听胶囊" }
    private val meter: LinearLayout
    private val microphone = MicIconView(context)
    private val waveView: WaveView
    private val compactWidth: Int
    private val compactHeight: Int
    private var showingWave = false
    private var compact = true
    private val quietInset = dp(6).toFloat()
    private var shownColor = CapsuleFeedback.Tone.BLUE
    private val blue = intArrayOf(0xFF266EEB.toInt(), 0xFF1E5ED8.toInt())
    private val amber = intArrayOf(0xFFB06009.toInt(), 0xFFA45207.toInt())
    private val red = intArrayOf(0xFFD53B42.toInt(), 0xFFBE3439.toInt())

    init {
        waveView = WaveView(context)
        meter = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            addView(microphone, dp(18), dp(18))
            addView(waveView, LinearLayout.LayoutParams(dp(30), dp(22)).apply { marginStart = dp(6) })
        }
        pillText = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            gravity = Gravity.CENTER
            includeFontPadding = false
            alpha = 0f
            visibility = View.INVISIBLE
            if (Build.VERSION.SDK_INT >= 29) breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        // 窗口按四个汉字和完全展开的声波预留空间。短反馈沿用静默宽度，字号跟随系统。
        compactWidth = maxOf(dp(58), kotlin.math.ceil(pillText.paint.measureText("向右滑动")).toInt() + dp(2))
        compactHeight = maxOf(dp(22), pillText.lineHeight + dp(2))
        val slot = FrameLayout(context).apply {
            addView(meter, FrameLayout.LayoutParams(compactWidth, compactHeight, Gravity.CENTER))
            addView(pillText, FrameLayout.LayoutParams(compactWidth, compactHeight, Gravity.CENTER))
        }
        pillView = CapsuleRow(pillText, blue).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(34)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            dividerDrawable = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setSize(dp(6), 1)
            }
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            TestAudio.attachIndicator(this)
            addView(slot, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        root.addView(pillView)
        waveView.onSpreadChanged = ::updateWaveWidth
        meter.animate().setUpdateListener { updateWaveWidth() }
    }

    // 保留文字占位和窗口尺寸。只移动麦克风和录音点，让声波中心、图标间距都稳定。
    private fun updateWaveWidth() {
        // 只有正在显示的声波能撑开底板。说完后切换为短文字不会再伸长一次。
        val inset = if (compact) quietInset * (1f - waveView.spread * meter.alpha) else 0f
        pillView.inset = inset
        val offset = if (meter.layoutDirection == View.LAYOUT_DIRECTION_RTL) -inset else inset
        microphone.translationX = offset
        if (pillView.childCount > 1) pillView.getChildAt(0).translationX = offset
    }

    /** 动画只重绘圆角矩形。渐变仅在窗口尺寸或提示颜色变化时创建。 */
    private class CapsuleRow(private val label: TextView, private var colors: IntArray) : LinearLayout(label.context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = 0x38FFFFFF
        }
        private val maxRadius = resources.displayMetrics.density * 17f
        var inset = 0f
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        init { setWillNotDraw(false) }

        fun tint(value: IntArray) {
            colors = value
            updateGradient()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateGradient()
        }

        private fun updateGradient() {
            if (width <= 0 || height <= 0) return
            fill.shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(),
                colors[0], colors[1], Shader.TileMode.CLAMP)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val edge = inset + .5f
            val half = (height - 1) * .5f
            val r = if (label.visibility == View.VISIBLE && label.lineCount > 1) minOf(half, maxRadius) else half
            canvas.drawRoundRect(edge, .5f, width - edge, height - .5f, r, r, fill)
            canvas.drawRoundRect(edge, .5f, width - edge, height - .5f, r, r, stroke)
            super.onDraw(canvas)
        }
    }

    /** 构建悬浮窗参数（由宿主服务 addView，类型沿用 TYPE_ACCESSIBILITY_OVERLAY） */
    fun windowParams(statusBarHeight: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            title = WINDOW_TITLE
            y = statusBarHeight + dp(2)
        }

    fun showVoiceLevel(level: Float) = waveView.offer(level)

    // 只隐去内容，不动常亮标志、窗口尺寸、编号、网格或会话状态。
    private val capture = CapsuleCapture(
        visible = { pillView.visibility = if (it) View.VISIBLE else View.INVISIBLE },
        afterDraw = ::afterTransparentFrame,
        schedule = { task, ms -> mainHandler.postDelayed(task, ms) },
        remove = { mainHandler.removeCallbacks(it) }
    )

    internal fun screenshot(send: () -> Boolean, rejected: () -> Unit): Boolean {
        if (!active || disposed || !root.isAttachedToWindow || !root.isShown) return send()
        return capture.request(send, rejected)
    }

    private fun afterTransparentFrame(ready: Runnable): () -> Unit {
        val tree = root.viewTreeObserver
        root.invalidate()
        if (Build.VERSION.SDK_INT >= 29 && root.isHardwareAccelerated) {
            tree.registerFrameCommitCallback(ready)
            return { if (tree.isAlive) tree.unregisterFrameCommitCallback(ready) }
        }
        // 软件绘制在本次遍历结束时提交。Android 9 硬件绘制则等下一帧，不能在 onDraw 内就截。
        val listener = ViewTreeObserver.OnDrawListener {
            if (root.isHardwareAccelerated) root.postOnAnimation(ready)
            else mainHandler.post(ready)
        }
        tree.addOnDrawListener(listener)
        return {
            if (tree.isAlive) tree.removeOnDrawListener(listener)
            root.removeCallbacks(ready)
        }
    }

    internal fun update(text: String?, persistent: Boolean = false,
                        tone: CapsuleFeedback.Tone = CapsuleFeedback.Tone.BLUE) = onMain {
        if (!active) return@onMain
        display(feedback.present(text, persistent, SystemClock.uptimeMillis(), tone))
    }

    internal fun assistantMessage(text: String, question: Boolean) = onMain {
        if (!active) return@onMain
        display(feedback.assistantMessage(text, question, SystemClock.uptimeMillis()))
    }

    private fun display(frame: CapsuleFeedback.Frame?) {
        if (frame == null) return
        mainHandler.removeCallbacks(revertRunnable)
        applyState(frame)
        if (frame.holdMs > 0L) mainHandler.postDelayed(revertRunnable, frame.holdMs)
    }

    private fun applyState(frame: CapsuleFeedback.Frame) {
        val text = frame.text
        val short = text == null || (text.length <= 12 && '\n' !in text &&
            pillText.paint.measureText(text) <= compactWidth)
        val fade = compact && short && frame.tone == CapsuleFeedback.Tone.BLUE &&
            shownColor == CapsuleFeedback.Tone.BLUE && root.isShown && root.isLaidOut && motionEnabled()
        if (shownColor != frame.tone) {
            shownColor = frame.tone
            pillView.tint(when (frame.tone) {
                CapsuleFeedback.Tone.RED -> red
                CapsuleFeedback.Tone.AMBER -> amber
                else -> blue
            })
        }
        if (short != compact) {
            compact = short
            val p = pillText.layoutParams
            p.width = if (short) compactWidth else FrameLayout.LayoutParams.WRAP_CONTENT
            p.height = if (short) compactHeight else FrameLayout.LayoutParams.WRAP_CONTENT
            pillText.layoutParams = p
        }
        if (text != null) {
            val lines = if (short) 1 else maxOf(2, frame.maxLines)
            if (!short) pillText.maxWidth = (context.resources.displayMetrics.widthPixels * .70f).toInt()
            if (pillText.maxLines != lines) pillText.maxLines = lines
            if (pillText.text != text) pillText.text = text
        }
        // 连续动作直接替换文字并重新计时，不闪回声波，不排队播放旧命令。
        if (showingWave == frame.showWave && fade) return
        showingWave = frame.showWave
        meter.animate().cancel()
        pillText.animate().cancel()
        val incoming = if (showingWave) meter else pillText
        val outgoing = if (showingWave) pillText else meter
        incoming.visibility = View.VISIBLE
        if (showingWave) waveView.setListening(true)
        fun finishSwap() {
            outgoing.visibility = View.INVISIBLE
            if (!showingWave) waveView.setListening(false)
            updateWaveWidth()
        }
        if (fade) {
            updateWaveWidth()
            outgoing.animate().alpha(0f).setDuration(80L).withEndAction { finishSwap() }.start()
            incoming.animate().alpha(1f).setDuration(125L).start()
        } else {
            incoming.alpha = 1f
            outgoing.alpha = 0f
            finishSwap()
        }
    }

    private val revertRunnable = Runnable {
        if (active) {
            feedback.reset()
            restoreStatus()
        }
    }

    private fun stopFeedback() {
        active = false
        capture.stop()
        mainHandler.removeCallbacks(revertRunnable)
        feedback.reset()
        waveView.setListening(false)
        showingWave = false
        meter.animate().cancel()
        pillText.animate().cancel()
    }

    fun dispose() {
        disposed = true
        stopFeedback()
        mainHandler.removeCallbacksAndMessages(null)
    }

    /** 悬浮窗参数引用（addView 时由宿主回填）：供运行中挂/摘 KEEP_SCREEN_ON 用 */
    internal var attachedParams: WindowManager.LayoutParams? = null

    /**
     * 会话期间屏幕常亮（v0.57.6 用户拍板方案 B）：胶囊可见期间屏幕不灭——
     * 语音操作不重置系统无操作息屏计时（注入手势也不算真人操作），看抖音非播放页
     * 1 分钟就灭屏，语音用户得反复唤醒。
     * **双保险设计**：FLAG_KEEP_SCREEN_ON 官方语义即「窗口**可见**期间生效」（GONE 本就不生效），
     * 这里仍按会话起止显式挂/摘，绝不依赖单一系统行为——会话结束/退出/锁屏/看门狗到期
     * 走 doHideBar 同一链路，标志必被摘除；亮屏时长被会话看门狗天然封顶（硬顶 25 分钟），
     * 不违反「不长时间强制亮屏」红线（防电量耗尽导致无法求救）。
     */
    fun setKeepScreenOn(keep: Boolean) {
        mainHandler.post {
            val p = attachedParams ?: return@post
            runCatching {
                p.flags = if (keep) p.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                          else p.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
                @Suppress("DEPRECATION")
                (context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager)
                    .updateViewLayout(root, p)
            }
        }
    }

    /** 显示浮层（会话开始）：淡入 */
    fun show() {
        onMain {
            if (disposed || active) return@onMain
            active = true
            pillView.visibility = View.VISIBLE
            update(null, persistent = true)
            root.animate().cancel()
            root.visibility = View.VISIBLE
            root.alpha = 0f
            root.animate().alpha(1f).setDuration(180L)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
    }

    /** 隐藏浮层（会话结束）：淡出后收起 */
    fun hide() {
        onMain {
            if (!active) return@onMain
            stopFeedback()
            root.animate().cancel()
            root.animate()
                .alpha(0f)
                .setDuration(180L)
                .withEndAction {
                    root.visibility = View.GONE
                    root.alpha = 1f
                }
                .start()
        }
    }


    /** iOS 风格白色麦克风图标（纯 Path 绘制，不依赖图片资源） */
    private class MicIconView(context: Context) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 0f
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            strokePaint.strokeWidth = w * 0.09f
            // 麦克风网头：竖直胶囊形
            val bodyW = w * 0.36f
            val bodyH = h * 0.46f
            val bodyL = (w - bodyW) / 2f
            val bodyT = h * 0.08f
            canvas.drawRoundRect(bodyL, bodyT, bodyL + bodyW, bodyT + bodyH, bodyW / 2f, bodyW / 2f, fillPaint)
            // U 型支架：下半圆弧
            val cx = w / 2f
            val arcR = w * 0.30f
            val arcTop = bodyT + bodyH * 0.28f
            canvas.drawArc(cx - arcR, arcTop, cx + arcR, arcTop + arcR * 2f, 0f, 180f, false, strokePaint)
            // 竖线底座
            val stemTop = arcTop + arcR * 2f - strokePaint.strokeWidth / 2f
            val stemBottom = h * 0.92f
            canvas.drawLine(cx, stemTop, cx, stemBottom, strokePaint)
        }
    }
}

package com.voicecontrol.app

import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.PopupMenu
import kotlin.math.abs
import kotlin.math.roundToInt

internal class ShortcutRecorderCapsule(private val service: VoiceControlService,
        private val control: (RecorderControl) -> Unit, private val system: (String) -> Unit) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private fun dp(value: Int) = (value*service.resources.displayMetrics.density).roundToInt()
    private val palette = ThemedActivity.applyDarkPref(service)
    private val bar = LinearLayout(service).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4),dp(2),dp(4),dp(2))
        background = GradientDrawable().apply {
            cornerRadius = dp(26).toFloat()
            setColor(palette.getColor(R.color.neu_bg))
            setStroke(1, palette.getColor(R.color.neu_rim_hi))
        }
        elevation = dp(3).toFloat()
    }
    private val params = WindowManager.LayoutParams(-2,-2,WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        x = dp(8)
        y = (service.shortcutScreenSize().second * .72f).roundToInt()
    }
    private fun Button.tone(ink: Int, surface: Int) {
        setTextColor(palette.getColor(ink))
        background = RippleDrawable(ColorStateList.valueOf(palette.getColor(R.color.press_wash)),
            GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(palette.getColor(surface))
            }, null)
    }

    private fun button(primary: Boolean = false) = Button(service).apply {
        textSize = 14f
        isAllCaps = false
        minWidth = 0
        minimumWidth = dp(48)
        minimumHeight = dp(48)
        minHeight = dp(48)
        setPadding(dp(8), 0, dp(8), 0)
        if (primary) tone(R.color.session_tint_text, R.color.session_tint_surface)
        else tone(R.color.text_primary, R.color.neu_bg)
        stateListAnimator = android.animation.AnimatorInflater.loadStateListAnimator(context, R.animator.press_icon)
        bar.addView(this)
    }
    private val grip = button().apply { stateListAnimator = null }
    private val pause = button()
    private val precision = button()
    private val finish = button(true)
    private var state = RecorderPhase.READY
    private var lastStyle: RecorderPhase? = null
    init {
        bar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (bar.isAttachedToWindow) {
                val (w, h) = service.shortcutScreenSize()
                val x = params.x.coerceIn(0, (w - bar.width).coerceAtLeast(0))
                val y = params.y.coerceIn(0, (h - bar.height - dp(32)).coerceAtLeast(0))
                if (x != params.x || y != params.y) {
                    params.x = x
                    params.y = y
                    wm.updateViewLayout(bar, params)
                }
            }
        }
        var downX = 0f
        var downY = 0f
        var originX = 0
        var originY = 0
        var moved = false
        val slop = ViewConfiguration.get(service).scaledTouchSlop
        grip.setOnClickListener {
            if (state == RecorderPhase.NATIVE) PopupMenu(service,grip).apply {
                ShortcutStep.SystemAction.values().forEach { action ->
                    menu.add(action.label).setOnMenuItemClickListener { system(action.command); true }
                }
            }.show()
        }
        grip.setOnTouchListener { v,e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; originX = params.x; originY = params.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX-downX
                    val dy = e.rawY-downY
                    if (abs(dx)>slop || abs(dy)>slop) moved = true
                    if (moved) {
                        val (w,h) = service.shortcutScreenSize()
                        params.x = (originX+dx.roundToInt()).coerceIn(0,(w-bar.width).coerceAtLeast(0))
                        params.y = (originY+dy.roundToInt()).coerceIn(0,(h-bar.height-dp(32)).coerceAtLeast(0))
                        wm.updateViewLayout(bar,params)
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) v.performClick()
            }
            true
        }
        pause.setOnClickListener { control(if (state == RecorderPhase.PAUSED) RecorderControl.RESUME else RecorderControl.PAUSE) }
        finish.setOnClickListener { control(if (state == RecorderPhase.READY) RecorderControl.START else RecorderControl.FINISH) }
        precision.setOnClickListener { control(if (state == RecorderPhase.NATIVE) RecorderControl.PRECISION else RecorderControl.CANCEL) }
    }
    fun show() { wm.addView(bar,params) }
    fun front() { wm.removeViewImmediate(bar); wm.addView(bar,params) }
    fun close() { if (bar.isAttachedToWindow) wm.removeViewImmediate(bar) }
    fun covers(x: Int, y: Int): Boolean {
        if (!bar.isAttachedToWindow || !bar.isShown) return false
        val pos = IntArray(2)
        bar.getLocationOnScreen(pos)
        return x in pos[0] until pos[0] + bar.width && y in pos[1] until pos[1] + bar.height
    }
    fun update(s: RecorderPhase, count: Int) {
        state = s
        val ready = s == RecorderPhase.READY
        val label = if (ready) "准备示范" else "⋮ $count 步"
        if (grip.text != label) grip.text = label
        grip.contentDescription = "已录 $count 步，拖动移动，点按系统操作"
        pause.visibility = if (ready) android.view.View.GONE else android.view.View.VISIBLE
        pause.text = if (s == RecorderPhase.PAUSED) "继续" else "暂停"
        pause.contentDescription = if (s == RecorderPhase.PAUSED) "继续录制" else "暂停录制"
        precision.text = when (s) {
            RecorderPhase.READY -> "取消示范"
            RecorderPhase.ARMED, RecorderPhase.CAPTURING, RecorderPhase.RELAYING -> "常规录制"
            else -> if (dp(245) * service.resources.configuration.fontScale > service.shortcutScreenSize().first) "精准" else "精准手势"
        }
        precision.contentDescription = if (s == RecorderPhase.NATIVE) "开启精准手势" else precision.text
        precision.isEnabled = s != RecorderPhase.PAUSED
        // 采集与代执行之间保持同一提示，避免每一笔都重绘按钮或改变命中位置。
        val style = when (s) {
            RecorderPhase.CAPTURING, RecorderPhase.RELAYING -> RecorderPhase.ARMED
            else -> s
        }
        if (style != lastStyle) {
            lastStyle = style
            when (style) {
                RecorderPhase.READY -> precision.tone(R.color.shortcut_discard_text, R.color.shortcut_discard_surface)
                RecorderPhase.ARMED -> precision.tone(android.R.color.white, R.color.button_blue)
                else -> precision.tone(R.color.text_primary, R.color.neu_bg)
            }
            precision.alpha = if (s == RecorderPhase.PAUSED) .5f else 1f
            if (s == RecorderPhase.PAUSED) pause.tone(R.color.session_notice_text, R.color.session_notice_surface)
            else pause.tone(R.color.text_primary, R.color.neu_bg)
        }
        finish.text = if (ready) "开始录制" else "完成"
        finish.contentDescription = if (ready) "开始录制" else "完成录制"

    }
}

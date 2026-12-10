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
    private val bar = LinearLayout(service).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4),dp(2),dp(4),dp(2))
        background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(service.getColor(R.color.neu_bg)) }
        elevation = dp(3).toFloat()
    }
    private val params = WindowManager.LayoutParams(-2,-2,WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        x = dp(8)
        y = (service.shortcutScreenSize().second * .72f).roundToInt()
    }
    private fun button(primary: Boolean = false) = Button(service).apply {
        textSize = 14f
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        minimumHeight = dp(46)
        minHeight = dp(46)
        setPadding(dp(8),0,dp(8),0)
        setTextColor(service.getColor(if (primary) R.color.session_tint_text else R.color.text_primary))
        background = RippleDrawable(ColorStateList.valueOf(0x26888888), GradientDrawable().apply {
            cornerRadius = dp(22).toFloat()
            setColor(service.getColor(if (primary) R.color.session_tint_surface else R.color.neu_bg))
        },null)
        stateListAnimator = null
        bar.addView(this)
    }
    private val grip = button()
    private val pause = button()
    private val precision = button()
    private val finish = button(true)
    private var state = RecorderPhase.READY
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
        grip.text = if (ready) "准备示范" else "⋮ $count 步"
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
        finish.text = if (ready) "开始录制" else "完成"
        finish.contentDescription = if (ready) "开始录制" else "完成录制"

    }
}

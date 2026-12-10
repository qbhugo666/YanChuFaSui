package com.voicecontrol.app

import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import kotlin.math.roundToInt

internal class ShortcutGesturePlayer(private val service: VoiceControlService, private val handler: Handler) {
    fun send(points: List<TracePoint>, alive: () -> Boolean, done: (Boolean) -> Unit, range: Boolean = false): Boolean {
        val (width,height) = service.shortcutScreenSize()
        if (points.isEmpty() || !alive()) return false
        val slop = if (range) 0f else (ViewConfiguration.get(service).scaledTouchSlop / 3f).coerceAtLeast(1f)
        val spans = GestureTiming.strokes(points,width,height,slop)
        if (spans.size > 1 && Build.VERSION.SDK_INT < 26) {
            VoiceControlService.updateBar("此系统无法保留手势中途停顿")
            return false
        }
        var previous: GestureDescription.StrokeDescription? = null
        var endX = 0f
        var endY = 0f
        fun dispatch(index: Int): Boolean {
            val span = spans[index]
            fun x(p: TracePoint) = (p.x*(width-1)).toFloat()
            fun y(p: TracePoint) = (p.y*(height-1)).toFloat()
            val path = Path().apply {
                moveTo(if (index == 0) x(span.first()) else endX, if (index == 0) y(span.first()) else endY)
                for (p in span.drop(1)) lineTo(x(p),y(p))
            }
            val duration = GestureTiming.duration(span, width, height, service.resources.displayMetrics.density, range)
            val more = index < spans.lastIndex
            val stroke = if (Build.VERSION.SDK_INT >= 26) {
                previous?.continueStroke(path,0,duration,more) ?: GestureDescription.StrokeDescription(path,0,duration,more)
            } else GestureDescription.StrokeDescription(path,0,duration)
            previous = stroke
            return service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription) {
                    if (!more) { done(true); return }
                    endX = x(span.last())
                    endY = y(span.last())
                    if (!alive() || !runCatching { dispatch(index + 1) }.getOrDefault(false)) {
                        if (Build.VERSION.SDK_INT >= 26) runCatching {
                            val lift = stroke.continueStroke(Path().apply { moveTo(endX,endY) },0,1,false)
                            service.dispatchGesture(GestureDescription.Builder().addStroke(lift).build(), null, handler)
                        }
                        done(false)
                    }
                }
                override fun onCancelled(g: GestureDescription) = done(false)
            },handler)
        }
        return runCatching { dispatch(0) }.getOrDefault(false)
    }
}

/** The input window stays below the capsule for the entire precision session. */
internal class SingleGestureProxy(private val service: VoiceControlService, private val handler: Handler,
    private val targets: ShortcutTargets, private val gestures: ShortcutGesturePlayer,
    private val phase: (RecorderPhase) -> Unit, private val live: () -> Boolean,
    private val capsuleCovers: (Int, Int) -> Boolean, private val raiseCapsule: () -> Unit,
    private val onEnd: (RecordedAction?, String?) -> Unit) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val params = WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT)
    private var overlay: Trail? = null
    private val gate = PrecisionGate()
    private val timeout = Runnable { end(null, "这一步已取消") }
    private var holdCheck: Runnable? = null
    private var frame: Runnable? = null
    private var delivery: Runnable? = null
    private class Trail(service: VoiceControlService) : View(service) {
        private val line = Path()
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x9676B4F9.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 3f * resources.displayMetrics.density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        fun start(x: Float, y: Float) { line.rewind(); line.moveTo(x, y); invalidate() }
        fun move(x: Float, y: Float) { line.lineTo(x, y); postInvalidateOnAnimation() }
        fun clear() { line.rewind(); invalidate() }
        override fun onDraw(canvas: Canvas) { canvas.drawPath(line, pen) }
    }

    private fun resetStroke() {
        gate.reset()
        handler.removeCallbacks(timeout)
        holdCheck?.let(handler::removeCallbacks)
        holdCheck = null
        frame?.let { overlay?.removeCallbacks(it) }
        frame = null
        delivery?.let(handler::removeCallbacks)
        delivery = null
        overlay?.clear()
    }
    fun close() {
        resetStroke()
        overlay?.let { runCatching { wm.removeViewImmediate(it) } }
        overlay = null
    }
    private fun end(step: RecordedAction?, info: String?) { resetStroke(); onEnd(step, info) }

    private fun touchable(view: Trail, on: Boolean): Boolean = runCatching {
        val flags = if (on) params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    else params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        if (flags != params.flags) {
            params.flags = flags
            wm.updateViewLayout(view, params)
        }
    }.isSuccess

    /** Let the layout transaction pass before dispatch. Either path delivers at most once. */
    private fun pass(ticket: Long, send: () -> Unit): Boolean {
        val view = overlay ?: return false
        if (!gate.startRelay(ticket)) return false
        view.clear()
        phase(RecorderPhase.RELAYING)
        if (!touchable(view, false)) { end(null, "未能放行手势"); return false }
        val earliest = SystemClock.uptimeMillis() + 30
        val once = object : Runnable {
            override fun run() {
                if (delivery !== this || !gate.relaying(ticket)) return
                handler.removeCallbacks(this)
                delivery = null
                frame?.let(view::removeCallbacks)
                frame = null
                if (live()) send() else end(null, "录制已中断")
            }
        }
        delivery = once
        var frames = 0
        frame = object : Runnable {
            override fun run() {
                if (delivery !== once) return
                if (++frames < 2) view.postOnAnimation(this)
                else handler.postAtTime(once, maxOf(earliest, SystemClock.uptimeMillis()))
            }
        }.also(view::postOnAnimation)
        handler.postDelayed(once, 55)
        return true
    }

    fun spoken(gesture: GestureDescription): Boolean {
        val ticket = gate.ticket
        return pass(ticket) {
            val duration = (0 until gesture.strokeCount).maxOf { gesture.getStroke(it).let { s -> s.startTime + s.duration } }
            handler.postDelayed(timeout, duration + 2500)
            val sent = runCatching { service.dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription) { if (gate.relaying(ticket)) end(null, null) }
                override fun onCancelled(g: GestureDescription) { if (gate.relaying(ticket)) end(null, "手势中断") }
            }, handler) }.getOrDefault(false)
            if (!sent && gate.relaying(ticket)) end(null, "手势未执行")
        }
    }

    fun arm(): Boolean {
        resetStroke()
        val ticket = gate.ticket
        val view = overlay ?: Trail(service).also {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            if (runCatching { wm.addView(it, params) }.isFailure) return false
            overlay = it
            if (runCatching(raiseCapsule).isFailure) { close(); return false }
        }
        var w = 0
        var h = 0
        var start: StepTarget? = null
        var windowId = -1
        val points = ArrayList<TracePoint>()
        var downTime = 0L
        var quietAtMs: Long? = null
        val slop = ViewConfiguration.get(service).scaledTouchSlop
        holdCheck = Runnable { quietAtMs = SystemClock.uptimeMillis() - downTime }
        fun sample(x: Float, y: Float, time: Long) {
            val p = TracePoint.fromScreen(x, y, w, h, time - downTime)
            val last = points.lastOrNull()
            if (last != null && p.ms < last.ms) return
            if (last != null && points.size < GestureTiming.MAX_POINTS - 1)
                GestureTiming.observedHold(last, p, quietAtMs, w, h, slop)?.let(points::add)
            quietAtMs = null
            if (last != p && points.size < GestureTiming.MAX_POINTS) points.add(p)
        }
        fun watchHold() { holdCheck?.let { handler.removeCallbacks(it); handler.postDelayed(it, GestureTiming.HOLD_MS) } }
        view.setOnTouchListener { _, e ->
            if (!gate.accepting(ticket)) return@setOnTouchListener true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val size = service.shortcutScreenSize()
                    w = size.first
                    h = size.second
                    val x = e.rawX.roundToInt()
                    val y = e.rawY.roundToInt()
                    if (!live() || w < 2 || h < 2) { end(null, "页面未就绪"); return@setOnTouchListener true }
                    start = targets.at(x, y)
                    windowId = service.shortcutWindowAt(x, y)?.id ?: -1
                    if (start == null || windowId < 0) { end(null, "此位置不能录制"); return@setOnTouchListener true }
                    phase(RecorderPhase.CAPTURING)
                    downTime = e.eventTime
                    sample(e.rawX, e.rawY, downTime)
                    view.start(e.x, e.y)
                    handler.postDelayed(timeout, 60_000)
                    watchHold()
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    val target = start ?: return@setOnTouchListener true
                    for (i in 0 until e.historySize) {
                        val x = e.getHistoricalX(i)
                        val y = e.getHistoricalY(i)
                        sample(TracePoint.historyRaw(x, e.rawX, e.x), TracePoint.historyRaw(y, e.rawY, e.y),
                            e.getHistoricalEventTime(i))
                        view.move(x, y)
                    }
                    sample(e.rawX, e.rawY, e.eventTime)
                    view.move(e.x, e.y)
                    if (points.size >= GestureTiming.MAX_POINTS) { end(null, "轨迹过长，请分两步示范"); return@setOnTouchListener true }
                    if (e.actionMasked == MotionEvent.ACTION_MOVE) { watchHold(); return@setOnTouchListener true }
                    view.clear()
                    if (points.size == 1) points.add(points.first().copy(ms = 1))
                    val tail = targets.at(e.rawX.roundToInt(), e.rawY.roundToInt())
                    val step = RecordedAction(RecordedKind.GESTURE, target, points.toList(), endpoint = tail)
                    handler.removeCallbacks(timeout)
                    holdCheck?.let(handler::removeCallbacks)
                    pass(ticket) {
                        val first = points.first()
                        val x = (first.x * (w - 1)).roundToInt()
                        val y = (first.y * (h - 1)).roundToInt()
                        if (service.shortcutScreenSize() != (w to h) || capsuleCovers(x, y) ||
                            service.shortcutWindowAt(x, y)?.id != windowId ||
                            targets.at(x, y)?.let { target.sameControl(it) && target.labelsAgree(it) } != true) {
                            end(null, "目标已变化，这一步未执行")
                        } else {
                            handler.postDelayed(timeout, points.last().ms + 3000)
                            val sent = gestures.send(points, { gate.relaying(ticket) && live() }, { ok ->
                                if (gate.relaying(ticket)) end(if (ok) step else null, if (ok) null else "手势中断，这一步未录入")
                            }, range = target.range)
                            if (!sent && gate.relaying(ticket)) end(null, "手势未执行")
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> end(null, "这一步已取消")
            }
            true
        }
        return touchable(view, true)
    }
}

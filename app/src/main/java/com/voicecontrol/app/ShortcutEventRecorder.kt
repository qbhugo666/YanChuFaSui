package com.voicecontrol.app

import android.os.Build
import android.os.Handler
import android.view.accessibility.AccessibilityEvent as Event

/** Android events stay in the callback. Only the current edit or scroll burst is kept. */
internal class ShortcutEventRecorder(private val handler: Handler, private val targets: ShortcutTargets,
        private val countChanged: () -> Unit, private val back: (Long) -> Unit,
        private val record: (RecordedAction) -> Unit) {
    private val buffer = ShortcutEventBuffer(record)
    val pending get() = buffer.pending
    private var lastPosition: Triple<StepTarget, Int, Int>? = null
    private val commitScroll = Runnable { buffer.flushScroll(); countChanged() }

    fun reset() {
        handler.removeCallbacks(commitScroll)
        buffer.reset()
        lastPosition = null
    }

    fun flush() {
        handler.removeCallbacks(commitScroll)
        buffer.flush()
    }

    fun accept(e: Event, screen: Pair<Int, Int>, suppress: (StepTarget, Int, Long, Double, Double) -> Boolean) {
        if (e.isPassword) return
        val n = e.source
        val click = e.eventType == Event.TYPE_VIEW_CLICKED
        val description = n?.contentDescription?.toString()?.takeIf { it.isNotBlank() } ?: e.contentDescription?.toString()
        if (click && RecordedBack.system(e.packageName?.toString().orEmpty(), n?.viewIdResourceName, description)) {
            n?.recycle()
            flush()
            back(e.eventTime)
            return
        }
        if (n == null) {
            if (click && RecordedBack.described(description)) { flush(); back(e.eventTime) }
            return
        }
        val hadPending = pending
        try {
            if (n.privateEditor()) return
            val clicked = e.eventType == Event.TYPE_VIEW_CLICKED || e.eventType == Event.TYPE_VIEW_LONG_CLICKED
            val target = targets.fromNode(n, justClicked = clicked) ?: run {
                if (click && RecordedBack.described(description)) { flush(); back(e.eventTime) }
                return
            }

            if (click && target.desc.isEmpty() && target.text.isEmpty() && target.id.isEmpty() && RecordedBack.described(description)) {
                flush()
                back(e.eventTime)
                return
            }
            when (e.eventType) {
                Event.TYPE_VIEW_CLICKED, Event.TYPE_VIEW_LONG_CLICKED -> {
                    if (suppress(target, e.eventType, e.eventTime, 0.0, 0.0)) return
                    flush()
                    val kind = if (e.eventType == Event.TYPE_VIEW_CLICKED) RecordedKind.TAP else RecordedKind.LONG_PRESS
                    record(RecordedAction(kind, target))
                }
                Event.TYPE_VIEW_FOCUSED -> buffer.focus(target)
                Event.TYPE_VIEW_TEXT_CHANGED -> {
                    if (!n.isEditable || !n.isFocused) return
                    val previous = e.beforeText?.toString() ?: if (e.fromIndex == 0 && e.removedCount == 0) "" else return
                    val next = if (Build.VERSION.SDK_INT >= 26 && n.isShowingHintText) ""
                        else e.text.singleOrNull()?.toString() ?: n.editorValue()
                    buffer.text(target, previous, next)
                }
                Event.TYPE_VIEW_SCROLLED -> {
                    val prev = lastPosition
                    lastPosition = Triple(target, e.scrollX, e.scrollY)
                    val dx = if (Build.VERSION.SDK_INT >= 28) e.scrollDeltaX else 0
                    val dy = if (Build.VERSION.SDK_INT >= 28) e.scrollDeltaY else 0
                    val useDelta = (dx != 0 || dy != 0) && !(dx == -1 && dy == -1)
                    val same = prev != null && prev.first.sameControl(target)
                    val x = if (useDelta) dx else if (same && e.scrollX >= 0 && prev!!.second >= 0) e.scrollX - prev.second else 0
                    val y = if (useDelta) dy else if (same && e.scrollY >= 0 && prev!!.third >= 0) e.scrollY - prev.third else 0
                    if (x == 0 && y == 0) return
                    val width = ((target.box.right - target.box.left) * screen.first).coerceAtLeast(1.0)
                    val height = ((target.box.bottom - target.box.top) * screen.second).coerceAtLeast(1.0)
                    val nx = x / width
                    val ny = y / height
                    if (suppress(target, e.eventType, e.eventTime, nx, ny)) return
                    buffer.scroll(target, nx, ny)
                    handler.removeCallbacks(commitScroll)
                    handler.postDelayed(commitScroll, 300L)
                }
            }
        } finally {
            n.recycle()
            if (hadPending != pending) countChanged()
        }
    }
}

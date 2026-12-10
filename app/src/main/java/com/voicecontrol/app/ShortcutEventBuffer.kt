package com.voicecontrol.app

import kotlin.math.abs

/** Coalesce changes to a field or a scroll container before persisting a single script step. */
internal class ShortcutEventBuffer(private val record: (RecordedAction) -> Unit) {
    private var field: StepTarget? = null
    private var before = ""
    private var after = ""
    private var scroll: RecordedAction? = null
    val pending get() = (field != null && before != after) || scroll != null

    fun reset() {
        field = null
        before = ""
        after = ""
        scroll = null
    }

    fun flush() {
        val current = field
        val edit = if (current != null && before != after) RecordedInput.between(before, after) else null
        field = null
        before = ""
        after = ""
        if (current != null && edit != null) record(RecordedAction(RecordedKind.INPUT, current, edit = edit))
        flushScroll()
    }

    fun focus(target: StepTarget) {
        if (field?.sameControl(target) == false) flush()
    }

    fun text(target: StepTarget, previous: String, next: String) {
        if (field?.sameControl(target) != true || previous != after) {
            flush()
            field = target
            before = previous
        }
        after = next
    }

    fun scroll(target: StepTarget, dx: Double, dy: Double) {
        if (dx == 0.0 && dy == 0.0) return
        val last = scroll
        val sameAxis = last != null && (abs(last.dx) > abs(last.dy)) == (abs(dx) > abs(dy))
        val sameDirection = last != null && if (abs(dx) > abs(dy)) last.dx * dx > 0 else last.dy * dy > 0
        if (last == null || !last.target.sameControl(target) || !sameAxis || !sameDirection) flush()
        scroll = RecordedAction(RecordedKind.SCROLL, target, dx = (scroll?.dx ?: 0.0) + dx, dy = (scroll?.dy ?: 0.0) + dy)
    }

    fun flushScroll() {
        val s = scroll ?: return
        scroll = null
        record(s)
    }
}

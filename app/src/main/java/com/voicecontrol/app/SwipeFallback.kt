package com.voicecontrol.app

import android.view.accessibility.AccessibilityNodeInfo
import com.voicecontrol.app.NumberBadgeLayout.Bounds

/** 流光、实际手势、复查共用一条轨迹。只有整条轨迹都在同一列表内才允许对其补滚。 */
internal data class SwipeSegment(
    val startX: Float, val startY: Float, val endX: Float, val endY: Float
) {
    val dist = kotlin.math.sqrt((endX - startX) * (endX - startX) + (endY - startY) * (endY - startY))

    fun inside(box: Bounds) = startX in box.left..box.right && endX in box.left..box.right &&
        startY in box.top..box.bottom && endY in box.top..box.bottom

    companion object {
        fun inArea(frame: Bounds, area: Bounds, dx: Float, dy: Float, minDistance: Int): SwipeSegment? {
            val vertical = dy != 0f
            val extent = if (vertical) area.bottom - area.top else area.right - area.left
            val distance = minOf(extent * .5f, minOf(frame.right - frame.left, frame.bottom - frame.top) * .4f)
            if (distance < minDistance || area.right <= area.left || area.bottom <= area.top) return null
            val x = if (vertical) ScrollPanel.verticalAxis((frame.left + frame.right) / 2, area.left, area.right)
                else (area.left + area.right) / 2
            val y = (area.top + area.bottom) / 2
            return SwipeSegment(x - dx * distance / 2, y - dy * distance / 2,
                x + dx * distance / 2, y + dy * distance / 2)
        }
    }
}

/**
 * 2026-12-19 红果实测：翻页不一定发滚动事件，普通 View 接受滚动也不代表翻页。
 * 一次口令只跟踪一个列表。手势中途和结束后都能确认原地不动，才给它一次方向动作。
 * 所有入口在服务主线程。异步任务只保存几何和标识，不保留 Android 节点或窗口正文。
 */
internal class SwipeFallback(
    private val clock: () -> Long,
    private val post: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit
) {
    data class Request(val owner: String, val window: Int, val vertical: Boolean, val forward: Boolean) {
        // 手指向上划，显示列表下方的内容。
        val listActionId = when {
            vertical && forward -> android.R.id.accessibilityActionScrollDown
            vertical -> android.R.id.accessibilityActionScrollUp
            forward -> android.R.id.accessibilityActionScrollRight
            else -> android.R.id.accessibilityActionScrollLeft
        }
        val genericActionId = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD

        fun action(actions: List<Int>, rows: List<Row>, columns: Int?): Int? {
            if (rows.none { separateRows(rows.first().box, it.box, vertical) }) return null
            if (listActionId in actions) return listActionId
            // 系统已列出方向时，缺失的方向可能正好到底，不能用“前进”绕过边界。
            if (actions.any { it in directions } || genericActionId !in actions || !vertical) return null
            // 旧列表只提供前进/后退。没有列数时，须有至少两行且横向重叠，不能猜横排和表格。
            val singleColumn = columns == 1 || ((columns == null || columns <= 0) &&
                rows.maxOf { it.box.left } < rows.minOf { it.box.right })
            return genericActionId.takeIf { singleColumn }
        }
    }

    data class Row(val id: Int, val box: Bounds, val row: Int?, val column: Int?)
    data class Position(
        val request: Request, val activeWindow: Int, val screen: Bounds, val viewport: Bounds,
        val panel: Bounds?, val list: Int, val listBox: Bounds, val resource: String?,
        val children: Int, val rows: List<Row>, val action: Int
    )

    // 仅在同一次检查中用新取到的节点执行。绝不重新找另一个列表或补一条全屏手势。
    class Live(val position: Position, val scroll: () -> Boolean)

    private var pending: Attempt? = null

    fun reset() {
        val old = pending ?: return
        pending = null
        remove(old.middle)
        remove(old.settled)
        remove(old.expire)
    }

    fun dispatch(
        before: Position?,
        duration: Long,
        inspect: () -> Live?,
        gesture: (((Boolean) -> Unit)?) -> Boolean
    ): Boolean {
        reset()
        if (before == null) return gesture(null)
        val attempt = Attempt(before, duration, inspect)
        pending = attempt
        val sent = gesture(attempt::finished)
        if (!sent) reset()
        else if (pending === attempt) {
            post(attempt.middle, duration / 2)
            post(attempt.expire, duration + MAX_EXTRA_MS)
        }
        return sent
    }

    private inner class Attempt(
        val before: Position, val duration: Long, val inspect: () -> Live?
    ) {
        val start = clock()
        var checked = false
        var completed = false
        val expire = Runnable { if (pending === this) reset() }
        val middle = Runnable {
            if (pending !== this) return@Runnable
            // 卡顿导致错过手势中段时，不能把两次落定后的相同布局当成没动。
            if (unchanged(duration) == null) reset()
            else checked = true
        }

        fun finished(success: Boolean) {
            if (pending !== this || completed) return
            completed = true
            if (!success || !checked) reset()
            else post(settled, SETTLE_MS)
        }

        val settled = Runnable {
            if (pending !== this) return@Runnable
            val live = unchanged(duration + MAX_EXTRA_MS)
            if (pending !== this) return@Runnable
            reset()
            live?.scroll?.invoke()
        }

        private fun unchanged(deadline: Long): Live? {
            if (clock() - start >= deadline) return null
            val live = inspect() ?: return null
            return live.takeIf { it.position == before && clock() - start < deadline }
        }
    }

    companion object {
        // 手势完成后等无障碍事件抵达。错过时限直接放弃，绝不在用户下一步操作时迟到。
        private const val SETTLE_MS = 180L
        private const val MAX_EXTRA_MS = 460L
        private val directions = setOf(android.R.id.accessibilityActionScrollUp,
            android.R.id.accessibilityActionScrollDown, android.R.id.accessibilityActionScrollLeft,
            android.R.id.accessibilityActionScrollRight)

        fun separateRows(a: Bounds, b: Bounds, vertical: Boolean): Boolean {
            if (a.left >= a.right || b.left >= b.right || a.top >= a.bottom || b.top >= b.bottom) return false
            return if (vertical) a.bottom <= b.top || b.bottom <= a.top
            else a.right <= b.left || b.right <= a.left
        }
    }
}

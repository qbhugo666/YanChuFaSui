package com.voicecontrol.app

import com.voicecontrol.app.NumberBadgeLayout.Bounds

internal object ScrollPanel {
    data class Window(val id: Int, val layer: Int, val focused: Boolean, val bounds: Bounds)

    /** 只在同一应用的窗口里选。侧边挂件不接管上下滑，前景面板仍优先于背后的列表。 */
    fun swipeWindow(activeId: Int, windows: List<Window>, vertical: Boolean, screen: Bounds? = null): Window? {
        val active = windows.firstOrNull { it.id == activeId } ?: return null
        if (!vertical) return windows.maxByOrNull { it.layer }
        // 搜索页实测有一条 2 px 宽、几乎全高的窗口。它既不能当抽屉，也不能当主页面。
        // 以短边为基准，横屏和分屏仍然允许有足够宽度的侧栏。
        val frame = screen ?: windows.maxBy { it.bounds.width }.bounds
        val center = (frame.left + frame.right) / 2
        val minWidth = minOf(frame.width, frame.height) * .18f
        val candidates = windows.filter { it.bounds.width >= minWidth || center in it.bounds.left..it.bounds.right }
        val anchor = if (active in candidates) active else
            candidates.maxByOrNull { it.bounds.width * it.bounds.height } ?: return null
        // 以同一应用承载当前窗口的主页面为基准，先找手指经过的中线。
        // 挂件即使刚被触碰、暂时拿到了焦点，也不能把手势起点移到侧边。
        // 侧窗可以越过内容区边缘（圆角、横屏安全区）。其中心落在主页面内即可。
        val ax = (anchor.bounds.left + anchor.bounds.right) / 2
        val ay = (anchor.bounds.top + anchor.bounds.bottom) / 2
        val page = candidates.filter { it.layer <= anchor.layer &&
            ax in it.bounds.left..it.bounds.right && ay in it.bounds.top..it.bounds.bottom }
            .maxByOrNull { it.bounds.width * it.bounds.height } ?: anchor
        val axis = (page.bounds.left + page.bounds.right) / 2
        return candidates.filter { it.layer >= page.layer && (
            axis in it.bounds.left..it.bounds.right ||
            it.bounds.height >= page.bounds.height * .70f
        ) }.maxByOrNull { it.layer } ?: anchor
    }

    /** 键盘打开后应用的窗口边界可能仍是整屏，手指与复查范围都应留在键盘上方。 */
    fun visibleBottom(viewport: Bounds, keyboards: List<Bounds>): Float {
        val axis = (viewport.left + viewport.right) / 2
        return keyboards.filter {
            axis in it.left..it.right && it.top < viewport.bottom && it.bottom > viewport.top &&
                it.bottom >= viewport.bottom - viewport.height * .12f
        }.minOfOrNull { maxOf(viewport.top, it.top) } ?: viewport.bottom
    }

    private val Bounds.width get() = right - left
    private val Bounds.height get() = bottom - top

    private fun isSideFeed(viewport: Bounds, box: Bounds) =
        box.top >= viewport.top + viewport.height * .4f &&
            kotlin.math.abs((box.left - viewport.left) - (viewport.right - box.right)) >= viewport.width * .08f

    // 只提供前进、后退的列表也可能挡住中线。扫描与选区要使用相同的附属区域判断。
    fun bottomList(viewport: Bounds, box: Bounds, vertical: Boolean): Boolean =
        box.bottom >= viewport.bottom - viewport.height * .12f &&
            (box.top > (viewport.top + viewport.bottom) / 2 || (vertical && isSideFeed(viewport, box)))

    // 键盘上沿可能另有一个小浮条。搜索页实测它会吃掉从中线开始的手势。
    // 只避让贴边且盖住起笔线的独立小控件，不改变真正的列表归属。
    fun aboveKeyboardBar(viewport: Bounds, panel: Bounds?, bars: List<Bounds>): Bounds? {
        val area = panel ?: viewport
        val x = verticalAxis((viewport.left + viewport.right) / 2, area.left, area.right)
        val top = bars.filter {
            it.bottom == viewport.bottom && it.width < viewport.width * .8f && x in it.left..it.right &&
                it.height < viewport.height * .25f && it.top < area.bottom
        }.minOfOrNull { it.top } ?: return panel
        return area.copy(bottom = maxOf(area.top, top))
    }

    fun verticalAxis(screenCenter: Float, left: Float, right: Float): Float {
        val margin = (right-left) * .1f
        return if (screenCenter in (left+margin)..(right-margin)) screenCenter else (left+right)/2
    }

    /** 通道要留在当前列表内。只有偏心列表的滑动线会被侧边小窗挡住。 */
    fun uncoveredLane(area: Bounds, selected: Window, windows: List<Window>): Bounds? {
        val x = (area.left + area.right) / 2
        val mid = (selected.bounds.left + selected.bounds.right) / 2
        var left = area.left
        var right = area.right
        for (window in windows) {
            if (window.layer <= selected.layer) continue
            val b = window.bounds
            if (b.bottom <= area.top || b.top >= area.bottom) continue
            if (b.right < mid) left = maxOf(left, b.right)
            if (b.left > mid) right = minOf(right, b.left)
        }
        return if (x > left && x < right) null else area.copy(left = left, right = right)
    }

    // 宽列表和整页列表重合时，两者交集内的手势由 Android 投给前面一层。
    // 分栏或上下并列的多个列表没有唯一目标，沿用页面原有滑动方式。
    fun interior(viewport: Bounds, regions: List<Bounds>, vertical: Boolean = true,
                 panes: Set<Bounds> = emptySet(), keyboardCutsPage: Boolean = false): Bounds? {
        val width = viewport.width
        val height = viewport.height
        // 视频可能在底部导航栏上方就结束，评论层却一直延伸到屏幕底部。
        // 整页容器不参与局部面板之间的包含判断。
        // 键盘可能只留出很窄的评论区。贴着键盘的列表按实际可见高度保留，
        // 即使剩余距离不足以发手势，也不能把滑动交给背后的视频。
        fun onKeyboard(b: Bounds) = vertical && keyboardCutsPage && b.bottom == viewport.bottom
        val inset = regions.distinct().filter {
            it.width >= width * .55f && it.height < height * .88f &&
                (it.height >= height * .18f || onKeyboard(it))
        }
        // 靠下、明显偏向一侧的内嵌列表是附属区域。独立窗口、声明为面板的节点、
        // 横跨页面的评论列表仍按原来的前景规则处理。
        val (attached, panels) = inset.partition { vertical && it !in panes && isSideFeed(viewport, it) }
        val target = panels.singleOrNull { inner -> panels.all { other -> other.contains(inner) } }
            ?: panels.singleOrNull { vertical && it in panes }
            ?: panels.singleOrNull { onKeyboard(it) && it.height < height * .18f }
        if (attached.isEmpty() || (target != null && (target in panes || target.top >= viewport.top + height * .25f)))
            return target
        // 仅忽略弹幕列表仍可能从弹幕上起笔。收窄到上方可用区域，补滚也只能在此区域内查找。
        val area = target ?: viewport
        val bottom = minOf(area.bottom, attached.minOf { it.top })
        // 上下等量收窄，尽量保留页面中心。弹幕向上延伸时，至少保留可用高度的一半。
        val top = area.top + minOf(area.bottom - bottom, (bottom - area.top) / 2)
        return area.copy(top = top, bottom = bottom)
    }

    // 先限定手指所在的面板，再选列表。前层不支持滚动时，不能退回它背后更大的列表。
    fun listIndex(viewport: Bounds, panel: Bounds?, boxes: List<Bounds>): Int? {
        val area = panel ?: viewport
        val x = (area.left + area.right) / 2
        val y = (area.top + area.bottom) / 2
        val covering = boxes.indices.filter { i ->
            val b = boxes[i]
            area.contains(b) && x in b.left..b.right && y in b.top..b.bottom
        }
        return covering.singleOrNull { i ->
            val b = boxes[i]
            b.right - b.left >= (area.right - area.left) * .55f &&
                b.bottom - b.top >= (area.bottom - area.top) * .4f &&
                covering.all { j -> boxes[j].contains(b) }
        }
    }

    private fun Bounds.contains(other: Bounds) = left <= other.left && top <= other.top &&
        right >= other.right && bottom >= other.bottom
}

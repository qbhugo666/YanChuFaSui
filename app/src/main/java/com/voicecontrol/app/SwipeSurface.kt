package com.voicecontrol.app

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo as Node
import com.voicecontrol.app.NumberBadgeLayout.Bounds
import com.voicecontrol.app.SwipeFallback.Request
import com.voicecontrol.app.SwipeFallback.Row

/** 只在当次扫描内使用。先确定前景区域，再考虑可以直接滚动的目标。 */
internal class SwipeSurface private constructor(
    val panel: Bounds?, private val list: Node?, private val box: Bounds?
) {
    companion object {
        private val listTypes = setOf("RecyclerView", "ListView", "GridView", "ExpandableListView")
        private val containers = setOf("ScrollView", "NestedScrollView", "HorizontalScrollView")
        private data class Visit(val node: Node, val parentList: Int?)

        private fun Node.clipped(area: Bounds): Bounds? {
            val r = Rect().also(::getBoundsInScreen)
            if (!r.intersect(area.left.toInt(), area.top.toInt(), area.right.toInt(), area.bottom.toInt())) return null
            return Bounds(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())
        }

        fun scan(root: Node, viewport: Bounds, budget: Int, vertical: Boolean = true,
                 keyboardCutsPage: Boolean = false): SwipeSurface {
            val regions = mutableListOf<Bounds>()
            val bars = mutableListOf<Bounds>()
            val panes = mutableSetOf<Bounds>()
            val boxes = mutableListOf<Bounds>()
            val nodes = mutableListOf<Node?>()
            val queue = ArrayDeque<Visit>()
            queue.add(Visit(root, null))
            var remaining = budget
            while (queue.isNotEmpty()) {
                val (node, parent) = queue.removeFirst()
                var inside = parent
                val type = node.className?.toString().orEmpty().substringAfterLast('.')
                val pager = type.contains("ViewPager")
                val container = type in containers
                val list = type in listTypes || container || node.isScrollable
                val pane = Build.VERSION.SDK_INT >= 28 && !node.paneTitle.isNullOrBlank()
                if (keyboardCutsPage && parent == null && !list && !pager && !pane && node.isVisibleToUser) {
                    node.clipped(viewport)?.let { if (it.bottom == viewport.bottom) bars.add(it) }
                }
                if (node.isVisibleToUser && (list || pager || pane)) {
                    val rect = node.clipped(viewport) ?: continue
                    val tall = rect.bottom - rect.top >= rect.right - rect.left
                    val verticalList = tall || node.actionList.any {
                        it.id == android.R.id.accessibilityActionScrollDown ||
                            it.id == android.R.id.accessibilityActionScrollUp
                    }
                    // 矮评论层即使只有一条、已经到底、没有滚动动作，仍然挡住背后的列表。
                    val lowerSheet = type in listTypes && ScrollPanel.bottomList(viewport, rect, vertical)
                    if (pane) panes.add(rect)
                    if (pane || (list && (verticalList || lowerSheet) && type != "HorizontalScrollView")) regions.add(rect)
                    // 包着真正列表的 ViewPager、单子项滚动容器也要继续往里找。
                    if (list && !pager && node.rangeInfo == null) {
                        // 同尺寸的父子容器只保留内层；同尺寸的兄弟列表仍有歧义，不能随便挑一个。
                        if (parent != null && boxes[parent] == rect) nodes[parent] = null
                        inside = boxes.size
                        boxes.add(rect)
                        nodes.add(node)
                        // 不可滚的外壳可能同时包含标题、横向推荐和真正可滚的搜索结果。
                        if (!container && node.childCount > 2 && (!vertical || node.isScrollable) &&
                            (type in listTypes || node.collectionInfo != null)) continue
                    }
                }
                for (index in 0 until node.childCount) {
                    if (--remaining < 0) break
                    node.getChild(index)?.let { queue.add(Visit(it, inside)) }
                }
            }
            val foreground = ScrollPanel.interior(viewport, regions, vertical, panes, keyboardCutsPage)
            val panel = if (bars.isEmpty()) foreground else ScrollPanel.aboveKeyboardBar(viewport, foreground, bars)
            val valid = nodes.indices.filter { nodes[it] != null }
            val i = if (remaining >= 0) ScrollPanel.listIndex(viewport, foreground, valid.map(boxes::get))?.let(valid::get) else null
            return SwipeSurface(panel, i?.let(nodes::get), i?.let(boxes::get))
        }
    }

    fun inspect(request: Request, activeWindow: Int, screen: Bounds, viewport: Bounds,
                refresh: Boolean, scroll: (Node, Int) -> Boolean): SwipeFallback.Live? {
        val node = list ?: return null
        val area = box ?: return null
        if (refresh && !node.refresh()) return null
        if (node.windowId != request.window || node.packageName?.toString() != request.owner ||
            !node.isVisibleToUser || !node.isEnabled || !node.isScrollable ||
            node.rangeInfo != null || node.isEditable || node.isPassword || node.clipped(viewport) != area) return null
        val type = node.className?.toString()?.substringAfterLast('.') ?: return null
        if (type !in listTypes && type !in containers && node.collectionInfo == null) return null
        val actions = node.actionList.map { it.id }
        if (request.listActionId !in actions && request.genericActionId !in actions) return null
        val rows = rows(node, area, refresh, type in containers) ?: return null
        val action = request.action(actions, rows, node.collectionInfo?.columnCount) ?: return null
        val position = SwipeFallback.Position(request, activeWindow, screen, viewport, panel,
            node.hashCode(), area, node.viewIdResourceName, node.childCount, rows, action)
        return SwipeFallback.Live(position) { scroll(node, action) }
    }

    // 行复用时，节点 ID 和落定位置有可能完全相同，另外比较行列索引。不读取列表文字。
    private fun rows(node: Node, area: Bounds, refresh: Boolean, wrapped: Boolean): List<Row>? {
        if (wrapped && node.childCount == 1) {
            val child = node.getChild(0) ?: return null
            try {
                if ((refresh && !child.refresh()) || child.isScrollable) return null
                return rows(child, area, refresh, false)
            } finally { child.recycle() }
        }
        val result = mutableListOf<Row>()
        for (i in 0 until minOf(node.childCount, 8)) {
            val child = node.getChild(i) ?: return null
            try {
                // refresh 绕开没有发滚动事件时系统仍保留的旧坐标。读不到就停止补救。
                if (refresh && !child.refresh()) return null
                if (!child.isVisibleToUser) continue
                val rect = child.clipped(area) ?: continue
                val item = child.collectionItemInfo
                result.add(Row(child.hashCode(), rect, item?.rowIndex, item?.columnIndex))
                if (result.size == 4) break
            } finally { child.recycle() }
        }
        return result.takeIf { it.size >= 2 }
    }
}

package com.voicecontrol.app

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Window
import com.voicecontrol.app.NumberBadgeLayout.Bounds
import java.security.MessageDigest

/** 实验室单步导航。模型只选择本页临时编号，没有坐标、跨应用启动或任意口令执行权限。 */
@Suppress("DEPRECATION")
internal class LabNavigator(
    private val service: VoiceControlService,
    private val searchLists: Boolean = false,
    private val recoverNavigation: Boolean = false,
) {
    data class Target(val id: Int, val label: String, val x: Int = 0, val y: Int = 0)
    data class Screen(
        val fingerprint: String,
        val packageName: String,
        val targets: List<Target>,
        val title: String? = null,
        val menu: LabListSearch.Menu? = null,
        val unavailable: List<String> = emptyList(),
        val back: Target? = null,
        val editorOpen: Boolean = false,
        val hasDraft: Boolean = false,
    ) {
        fun uniqueTarget(id: Int): Target? {
            if (id <= 0) return null
            val hit = targets.singleOrNull { it.id == id } ?: return null
            if (LabNavigatorRules.label(hit.label) != hit.label) return null
            return hit.takeIf { targets.count { other -> other.label == hit.label } == 1 }
        }
    }

    private fun unlocked() = service.getSystemService(PowerManager::class.java).isInteractive &&
        !service.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun settings(app: ApplicationInfo) = app.packageName == "com.android.settings" &&
        app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0

    private data class Launch(val request: String, val component: ComponentName, val time: Long, val onlyOpen: Boolean)
    @Volatile private var pending: Launch? = null

    /** 仅从用户原话匹配本人资料下唯一的启动器条目。查询可在工作线程运行。 */
    fun launchPackage(goal: String): String? = runCatching {
        pending = null
        val request = LabNavigatorRules.requestedName(goal) ?: return null
        val launcher = service.getSystemService(LauncherApps::class.java)
        val profile = Process.myUserHandle()
        val found = launcher.getActivityList(null, profile).asSequence().filter {
            val owner = it.componentName.packageName
            owner != service.packageName && LabNavigatorRules.allowedPackage(owner) &&
                LabNavigatorRules.matchesApp(request, it.label.toString(), settings(it.applicationInfo))
        }.distinctBy { it.componentName }.singleOrNull() ?: return null
        val onlyOpen = LabNavigatorRules.onlyOpen(request, found.label.toString(), settings(found.applicationInfo))
        pending = Launch(request, found.componentName, SystemClock.elapsedRealtime(), onlyOpen)
        found.componentName.packageName
    }.getOrNull()

    fun launchComponent(): String? = pending?.component?.flattenToString()
    fun onlyOpen() = pending?.onlyOpen == true

    fun openNamedApp(goal: String): Boolean = runCatching {
        if (!unlocked()) return false
        val request = LabNavigatorRules.requestedName(goal) ?: return false
        val entry = pending ?: return false
        pending = null
        if (entry.request != request || SystemClock.elapsedRealtime() - entry.time !in 0..8_000L) return false
        val profile = Process.myUserHandle()
        val launcher = service.getSystemService(LauncherApps::class.java)
        if (!launcher.isActivityEnabled(entry.component, profile)) return false
        launcher.startMainActivity(entry.component, profile, null, null)
        true
    }.getOrDefault(false)

    fun snapshot(): Screen? = scan(null, null)

    /** 当前应用和可操作菜单是两件事。弹出键盘时也不能误以为需要再启动一次应用。 */
    fun foregroundPackage(): String? = runCatching {
        if (!unlocked()) return null
        val root = service.rootInActiveWindow ?: return null
        try {
            val app = service.readInteractiveWindows().singleOrNull {
                it.type == Window.TYPE_APPLICATION && it.id == root.windowId && (it.isActive || it.isFocused)
            } ?: return null
            root.packageName?.toString()?.takeIf { app.id >= 0 && LabNavigatorRules.allowedPackage(it) }
        } finally { root.recycle() }
    }.getOrNull()

    fun click(screen: Screen, id: Int, live: () -> Boolean = { true }) = id > 0 && scan(screen, id, live) != null

    fun back(screen: Screen, live: () -> Boolean): Boolean = recoverNavigation &&
        screen.back?.id == LabReturnControl.ID && scan(screen, LabReturnControl.ID, live) != null

    fun scroll(screen: Screen, live: () -> Boolean) = searchLists && screen.menu?.action != null &&
        scan(screen, null, live) != null

    // 胶囊展开提问时可能正好经过返回键。仅跳过自有且不接收触摸的胶囊和单层编号。
    private fun ownFeedback(window: Window): Boolean {
        if (!recoverNavigation || window.type != Window.TYPE_ACCESSIBILITY_OVERLAY) return false
        val bar = window.title?.toString() == IslandBar.WINDOW_TITLE
        if (!bar && VoiceControlService.visibleLabelCount() == null) return false
        val root = window.root ?: return false
        return try {
            (bar || root.childCount == 0) && LabViewFrame.passiveBar(root.packageName?.toString(), service.packageName,
                window.isActive || window.isFocused, root.isFocusable || root.isClickable ||
                    root.isLongClickable || root.isEditable || root.isScrollable)
        } finally { root.recycle() }
    }

    private data class Hit(val label: String, val box: Rect, val node: Node)
    private fun scan(expected: Screen?, id: Int?, live: () -> Boolean = { true }): Screen? = runCatching {
        if (!unlocked()) return null
        val root = service.rootInActiveWindow ?: return null
        val hits = mutableListOf<Hit>()
        val lists = if (searchLists) mutableListOf<Node>() else null
        try {
            val owner = root.packageName?.toString() ?: return null
            if (!LabNavigatorRules.allowedPackage(owner)) return null
            val windows = service.readInteractiveWindows()
            val active = windows.singleOrNull { it.id == root.windowId && it.type == Window.TYPE_APPLICATION &&
                (it.isActive || it.isFocused) } ?: return null
            val (width, height) = service.shortcutScreenSize()
            val screen = Rect(0, 0, width, height)
            if (!screen.intersect(Rect().also(active::getBoundsInScreen))) return null
            val above = windows.filter { it.layer > active.layer && !ownFeedback(it) }
            if (above.any { it.type == Window.TYPE_APPLICATION }) return null
            val keyboard = above.any { it.type == Window.TYPE_INPUT_METHOD }
            if (keyboard && !recoverNavigation) return null
            val covers = above.map {
                if (Build.VERSION.SDK_INT >= 30) Region().also(it::getRegionInScreen)
                else Region(Rect().also(it::getBoundsInScreen))
            }
            for ((i, region) in covers.withIndex()) {
                if (above[i].type == Window.TYPE_INPUT_METHOD) {
                    if (region.bounds.top < screen.top + screen.height() / 4) return null
                } else if (region.contains(screen.centerX(), screen.centerY())) return null
            }
            val systemSettings = owner == "com.android.settings" &&
                settings(service.packageManager.getApplicationInfo(owner, 0))
            val frame = Frame(active, owner, screen, covers, hits, systemSettings, lists, recoverNavigation)
            frame.visit(root, null, 0)
            val current = frame.result(keyboard) ?: return null
            if (expected != null && id == null) {
                val list = lists?.singleOrNull() ?: return null
                val menu = expected.menu ?: return null
                val action = menu.action ?: return null
                if (expected != current || !list.refresh() || frame.menu(list) != menu) return null
                val box = Rect().also(list::getBoundsInScreen)
                if (service.shortcutWindowAt(box.centerX(), box.centerY())?.id != active.id ||
                    !unlocked() || !live() || !list.performAction(action)) return null
            } else if (expected != null && id != null) {
                val target = if (id == LabReturnControl.ID) {
                    if (!recoverNavigation) return null
                    LabReturnControl.selected(expected, current) ?: return null
                } else selected(expected, id, current) ?: return null
                val hit = hits.singleOrNull {
                    it.label == target.label && it.box.centerX() == target.x && it.box.centerY() == target.y
                } ?: return null
                val node = hit.node
                if (!unlocked() || !refreshSameControl(node) || !node.isVisibleToUser || !node.isEnabled ||
                    !node.isClickable || forbidden(node) || node.windowId != active.id ||
                    node.packageName?.toString() != owner || Rect().also(node::getBoundsInScreen) != hit.box ||
                    service.shortcutWindowAt(target.x, target.y)?.id != active.id) return null
                // 2026-12-20：不把控件失败降级为坐标点击，也不自动重试已经派发的动作。
                if (!live() || !node.performAction(Node.ACTION_CLICK)) return null
            }
            current
        } finally {
            lists?.forEach { it.recycle() }
            hits.forEach { it.node.recycle() }
            root.recycle()
        }
    }.getOrNull()

    // 列表复用同一个位置时，光看中心坐标不够。按钮在扫描期间已经换字或换了用途就放弃。
    private fun refreshSameControl(node: Node): Boolean {
        val key = node.viewIdResourceName
        val kind = node.className?.toString()
        val text = node.text?.toString()
        val desc = node.contentDescription?.toString()
        val children = node.childCount
        return node.refresh() && key == node.viewIdResourceName && kind == node.className?.toString() &&
            text == node.text?.toString() && desc == node.contentDescription?.toString() &&
            children == node.childCount && node.actionList.any { it.id == Node.ACTION_CLICK } &&
            (Build.VERSION.SDK_INT < 34 || !node.isAccessibilityDataSensitive)
    }

    /** 一次遍历同时找出可点击行及其子标题。只在本次 scan 内持有节点，不跨网络等待。 */
    private class Frame(
        private val window: Window, private val owner: String, private val screen: Rect,
        private val covers: List<Region>, private val hits: MutableList<Hit>, private val settings: Boolean,
        private val lists: MutableList<Node>?, private val recover: Boolean,
    ) {
        private var visits = 0
        private var invalid = false
        private val structure = StringBuilder().append(owner).append('/').append(window.id).append(screen)
        private var title: String? = null
        private var titlePriority = 0
        private var editorOpen = false
        private var editorFocused = false
        private var hasDraft = false
        private var sensitive = false

        init {
            val name = window.title?.toString().orEmpty()
            if (inspect(name)) title = LabNavigatorRules.title(name)
            if (recover && LabReturnControl.sensitive(name)) invalid = true
        }

        private fun title(value: String, priority: Int) {
            if (recover && LabReturnControl.sensitive(value)) {
                if (priority >= 2) invalid = true else sensitive = true
                return
            }
            val word = LabNavigatorRules.title(value) ?: return
            if (priority > titlePriority) {
                title = word
                titlePriority = priority
            } else if (priority == titlePriority && title != word) title = null
        }

        private fun inspect(text: String): Boolean {
            if (text.isBlank()) return true
            if (text.length > 512 || LabNavigatorRules.injection(text)) {
                invalid = true
                return false
            }
            return true
        }

        fun visit(node: Node, parent: LabNavigatorRules.Button?, depth: Int, parentBack: LabReturnControl? = null) {
            if (invalid) return
            if (++visits > 560 || depth > 32 || node.childCount > 160) {
                invalid = true
                return
            }
            if (!node.isVisibleToUser) return
            val rect = Rect().also(node::getBoundsInScreen)
            if (!Rect.intersects(screen, rect)) return
            if (node.windowId != window.id || node.packageName?.toString() != owner) {
                parent?.blocked = true
                parentBack?.blocked = true
                return
            }
            if (node.privateEditor() || !recover && node.isEditable && node.isFocused ||
                Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive) {
                invalid = true
                return
            }
            val key = node.viewIdResourceName.orEmpty().substringAfterLast('/')
            val kind = node.className?.toString().orEmpty()
            if (node.isEditable || recover && kind.endsWith("EditText")) {
                parent?.blocked = true
                parentBack?.blocked = true
                if (recover) {
                    if (LabReturnControl.sensitive(key) || LabReturnControl.sensitive(node.contentDescription) ||
                        Build.VERSION.SDK_INT >= 26 && LabReturnControl.sensitive(node.hintText)) {
                        invalid = true
                        return
                    }
                    editorOpen = true
                    if (node.isFocused) editorFocused = true
                    val draft = node.editorValue()
                    if (draft.isNotEmpty()) hasDraft = true
                    // 仅纳入本地页面摘要。确认前内容发生变化时，原快照不能再用。
                    structure.append("|editor").append(rect).append(node.isFocused)
                        .append(draft.length).append(':').append(draft)
                }
                return
            }
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            if (!inspect(text) || !inspect(desc)) return
            if (recover && (LabReturnControl.sensitive(key) ||
                    (node.isClickable || rect.top < screen.top + screen.height() / 6) &&
                    (LabReturnControl.sensitive(text) || LabReturnControl.sensitive(desc)))) sensitive = true
            val titleText = text.ifBlank { desc }
            if (Build.VERSION.SDK_INT >= 28) {
                val pane = node.paneTitle?.toString().orEmpty()
                if (!inspect(pane)) return
                title(pane, 2)
                if (node.isHeading && !node.isClickable && parent == null &&
                    rect.centerY() < screen.top + screen.height() / 5) title(titleText, 2)
            }
            if (LabNavigatorRules.titleId(key)) title(titleText, 3)
            if (node.isSelected) title(titleText, 1)
            if (lists != null && lists.size < 2 && node.isScrollable) lists.add(Node.obtain(node))
            // 仅本机摘要用于对比。窗口、控件结构、文字或位置变化都让旧编号失效。
            structure.append('|').append(depth).append(kind).append(':').append(key).append(rect)
                .append(node.isEnabled).append(node.isClickable).append(node.isSelected)
                .append(text.length).append(':').append(text).append(desc.length).append(':').append(desc)
            if (!node.isEnabled || forbidden(node) || kind.endsWith("WebView")) {
                parent?.blocked = true
                parentBack?.blocked = true
                return
            }
            val clickable = node.isClickable
            val group = if (clickable) {
                parent?.blocked = true
                parentBack?.blocked = true
                LabNavigatorRules.Button(allowBadge = rect.top >= screen.top + screen.height() * 3 / 4 &&
                    rect.width() < screen.width() / 2)
            } else parent
            val back = if (!clickable) parentBack else if (recover && LabReturnControl.inCorner(
                    rect.left - screen.left, rect.top - screen.top, rect.width(), rect.height(),
                    screen.width(), screen.height())) LabReturnControl() else null
            back?.add(key, text, desc)
            // 系统设置的副标题往往是亮度百分比或当前字号。不能作为独立导航目标。
            if (!settings || node.viewIdResourceName != "android:id/summary" || clickable) {
                group?.add(text, settings && !clickable)
                group?.add(desc, settings && !clickable)
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child == null) {
                    invalid = true
                    return
                }
                try { visit(child, group, depth + 1, back) } finally { child.recycle() }
                if (invalid) return
            }
            if (!clickable || group == null || node.actionList.none { it.id == Node.ACTION_CLICK }) return
            val label = if (back?.named == true) {
                if (!back.accepted) return
                LabReturnControl.LABEL
            } else {
                if (group.blocked) return
                group.name ?: return
            }
            if (hits.size >= 80) invalid = true else hits.add(Hit(label, rect, Node.obtain(node)))
        }

        private fun exposed(hit: Hit): Boolean {
            val box = hit.box
            val x = box.centerX()
            val y = box.centerY()
            return screen.contains(box) && covers.none { it.contains(x, y) }
        }

        // 复用普通滑动的方向核对，只操作该列表的无障碍动作，不退回全屏手势。
        fun menu(node: Node): LabListSearch.Menu? {
            if (!LabNavigatorRules.settingsMenu(title) ||
                !node.isVisibleToUser || !node.isEnabled || !node.isScrollable || forbidden(node) ||
                node.windowId != window.id || node.packageName?.toString() != owner ||
                (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)) return null
            val kind = node.className?.toString()?.substringAfterLast('.') ?: return null
            if (kind !in verticalLists || (node.collectionInfo?.columnCount ?: 0) > 1) return null
            val area = Rect().also(node::getBoundsInScreen)
            if (!area.intersect(screen) || area.width() < screen.width() / 2 ||
                area.height() < screen.height() / 3 || covers.any { it.contains(area.centerX(), area.centerY()) }) return null
            // 普通应用必须同时有明确的工具栏标题和对应设置行。聊天里一条写着「设置」的消息不满足条件。
            if (!settings && (titlePriority < 3 || hits.none {
                    LabNavigatorRules.settingsItem(it.label) && area.contains(it.box.centerX(), it.box.centerY())
                })) return null
            val rows = rows(node, area, kind == "ScrollView" || kind == "NestedScrollView") ?: return null
            val id = LabListSearch.ListId(window.id, node.hashCode(), node.viewIdResourceName, kind,
                screen.width(), screen.height())
            return LabListSearch.verticalMenu(id, owner, area.centerX(), rows,
                node.actionList.map { it.id }, node.collectionInfo?.columnCount)
        }

        private fun rows(list: Node, area: Rect, wrapped: Boolean): List<SwipeFallback.Row>? {
            if (wrapped && list.childCount == 1) {
                val child = list.getChild(0) ?: return null
                try { return rows(child, area, false) } finally { child.recycle() }
            }
            val rows = mutableListOf<SwipeFallback.Row>()
            for (i in 0 until minOf(64, list.childCount)) {
                val child = list.getChild(i) ?: return null
                try {
                    val box = Rect().also(child::getBoundsInScreen)
                    if (!child.isVisibleToUser || !box.intersect(area)) continue
                    val item = child.collectionItemInfo
                    val bounds = Bounds(box.left.toFloat(), box.top.toFloat(), box.right.toFloat(), box.bottom.toFloat())
                    rows.add(SwipeFallback.Row(child.hashCode(), bounds, item?.rowIndex, item?.columnIndex))
                    if (rows.size >= 6) break
                } finally { child.recycle() }
            }
            return rows
        }

        fun result(keyboard: Boolean): Screen? {
            if (invalid || visits <= 1 || keyboard && !editorOpen) return null
            val bytes = MessageDigest.getInstance("SHA-256").digest(structure.toString().toByteArray())
            val fingerprint = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            // 返回只保留在本地。先排除重名，再排除被任何浮窗部分盖住的按钮。
            val back = hits.singleOrNull { it.label == LabReturnControl.LABEL }?.takeIf { hit ->
                recover && !sensitive && screen.contains(hit.box) &&
                    covers.none { Region(it).op(hit.box, Region.Op.INTERSECT) }
            }?.let { Target(LabReturnControl.ID, LabReturnControl.LABEL, it.box.centerX(), it.box.centerY()) }
            // 聊天行绝不作为菜单。系统设置首页可能自带未使用的搜索框，保留原有设置导航。
            if (editorOpen && (!settings || editorFocused || hasDraft || keyboard)) return Screen(fingerprint, owner, emptyList(),
                back = back, editorOpen = true, hasDraft = hasDraft)
            // 先去歧义再排除裁切和遮挡。另一个同名按钮只露出了一半时，也不能擅自点第一个。
            val candidates = hits.filterNot { it.label == LabReturnControl.LABEL }
                .sortedWith(compareBy({ it.box.top }, { it.box.left }))
            val entries = uniqueLabels(candidates.map { Target(0, it.label, it.box.centerX(), it.box.centerY()) }) {
                target -> exposed(candidates.first { it.label == target.label })
            }
            val menu = lists?.singleOrNull()?.let(::menu)
            val unavailable = candidates.map { it.label } - entries.map { it.label }.toSet()
            return Screen(fingerprint, owner, entries, title, menu, unavailable, back, editorOpen)
        }
    }

    companion object {
        private val verticalLists = setOf("ListView", "RecyclerView", "NestedScrollView", "ScrollView")
        private fun forbidden(n: Node) = n.isCheckable || n.isEditable || n.privateEditor() ||
            n.rangeInfo != null || LabNavigatorRules.unsafeControl(
                n.viewIdResourceName.orEmpty().substringAfterLast('/'), n.className?.toString().orEmpty()
            )

        internal fun uniqueLabels(targets: List<Target>, visible: (Target) -> Boolean = { true }): List<Target> {
            val counts = targets.groupingBy { it.label }.eachCount()
            val centers = targets.groupingBy { it.x to it.y }.eachCount()
            return targets.filter {
                counts[it.label] == 1 && centers[it.x to it.y] == 1 &&
                    LabNavigatorRules.label(it.label) == it.label && visible(it)
            }.take(32).mapIndexed { i, t -> t.copy(id = i + 1) }
        }

        internal fun selected(old: Screen, id: Int, current: Screen): Target? =
            if (old == current) current.uniqueTarget(id) else null
    }
}

package com.voicecontrol.app

import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent as Event
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Window
import java.util.ArrayDeque

/** Reads just the foreground windows. The active application is often still the launcher during a pull. */
internal class SystemPanelWindows(private val service: VoiceControlService) {
    private var hintId = -1
    private var hint: ShortcutStep.SystemAction? = null
    private var hintAt = 0L

    fun clearHint() { hint = null; hintId = -1 }

    fun windowHint(e: Event) {
        if (Build.VERSION.SDK_INT >= 28 && e.eventType == Event.TYPE_WINDOWS_CHANGED &&
            e.windowId == hintId && e.windowChanges and Event.WINDOWS_CHANGE_REMOVED != 0) clearHint()
        if (!SystemPanelLayout.systemOwner(e.packageName?.toString()) || e.windowId < 0) return
        val paneEvent = Build.VERSION.SDK_INT >= 28 && e.contentChangeTypes and
            (Event.CONTENT_CHANGE_TYPE_PANE_APPEARED or Event.CONTENT_CHANGE_TYPE_PANE_TITLE) != 0
        val cls = e.className?.toString().orEmpty()
        val namedPanel = cls.contains("ControlCenter") || cls.contains("NotificationPanel") || cls.endsWith("QSPanel")
        if (!paneEvent && !(e.eventType == Event.TYPE_WINDOW_STATE_CHANGED && namedPanel)) return
        val named = SystemPanelLayout.title(e.text.singleOrNull()) ?: return
        hint = named
        hintId = e.windowId
        hintAt = e.eventTime
    }

    /** 共用覆盖范围和触摸区域判断，顶端通知小条不能替换当前页面。 */
    private fun coversPanel(window: Window, bounds: Rect, width: Int, height: Int): Boolean {
        if (!SystemPanelLayout.coversScreen(bounds.left, bounds.top, bounds.right, bounds.bottom, width, height) ||
            SystemPanelLayout.transient(window.title?.toString().orEmpty())) return false
        if (Build.VERSION.SDK_INT < 30) return true
        val region = Region().also(window::getRegionInScreen)
        return region.contains(width / 3, height / 2) || region.contains(2 * width / 3, height / 2)
    }

    /** 控制中心已展开、活动根却仍在桌面时，编号和执行必须看到同一面板。 */
    fun controlsAbove(windows: List<Window>, activeId: Int): Node? {
        val layer = windows.firstOrNull { it.id == activeId }?.layer ?: return null
        val (width, height) = service.shortcutScreenSize()
        for (window in windows.sortedByDescending { it.layer }) {
            if (window.layer <= layer) break
            if (window.type != Window.TYPE_SYSTEM && window.type != Window.TYPE_APPLICATION) continue
            if (!coversPanel(window, Rect().also(window::getBoundsInScreen), width, height)) continue
            val root = window.root ?: return null
            val panel = classify(root, window.type == Window.TYPE_SYSTEM, window.id, window.isFocused,
                window.title, width, height)
            if (panel is PanelScene.Open && panel.action == ShortcutStep.SystemAction.CONTROLS) return root
            root.recycle()
            return null
        }
        return null
    }

    fun read(): PanelScene {
        val (width, height) = service.shortcutScreenSize()
        val windows = service.readInteractiveWindows().sortedByDescending { it.layer }
        if (windows.isEmpty()) {
            val root = service.rootInActiveWindow ?: return PanelScene.Unknown
            try {
                val bounds = Rect().also(root::getBoundsInScreen)
                if (root.packageName?.toString() == "com.android.systemui" &&
                    SystemPanelLayout.coversScreen(bounds.left, bounds.top, bounds.right, bounds.bottom, width, height))
                    return classify(root, true, root.windowId, true, null, width, height) ?: PanelScene.Unknown
                return PanelScene.Unknown
            } finally { root.recycle() }
        }
        var appVisible = false
        try {
            for (window in windows) {
                if (window.type != Window.TYPE_SYSTEM && window.type != Window.TYPE_APPLICATION) continue
                val bounds = Rect().also(window::getBoundsInScreen)
                if (window.type == Window.TYPE_APPLICATION && !bounds.isEmpty && window.isFocused) appVisible = true
                if (!coversPanel(window, bounds, width, height)) continue
                val root = window.root ?: service.rootInActiveWindow?.let {
                    if (it.windowId == window.id) it else { it.recycle(); null }
                }
                if (root == null) return PanelScene.Unknown
                try {
                    val scene = classify(root, window.type == Window.TYPE_SYSTEM, window.id, window.isFocused,
                        window.title, width, height)
                    if (scene != null) return scene
                } finally { root.recycle() }
            }
            return if (appVisible) PanelScene.Closed else PanelScene.Unknown
        } finally {
            windows.forEach { it.recycle() }
        }
    }

    private fun classify(root: Node, systemWindow: Boolean, id: Int, focused: Boolean, title: CharSequence?,
                         width: Int, height: Int): PanelScene? =
        SystemPanelLayout.windowScene(root.packageName?.toString(), systemWindow, id, focused,
            root.className?.toString().orEmpty(), root.viewIdResourceName.orEmpty()) {
            val evidence = SystemPanelEvidence(title)
            if (id == hintId && SystemClock.uptimeMillis() - hintAt in 0..600) evidence.pane(hint)
            inspect(root, width, height, evidence)
            evidence.action(focused)
        }

    private fun inspect(root: Node, width: Int, height: Int, evidence: SystemPanelEvidence) {
        val bounds = Rect()
        val queue = ArrayDeque<Node>()
        queue.add(root)
        var fetched = 1
        try {
            while (queue.isNotEmpty()) {
                val n = queue.removeFirst()
                try {
                    val id = n.viewIdResourceName.orEmpty().substringAfterLast('/')
                    val cls = n.className?.toString().orEmpty()
                    // Stop at a notification card, before any app-provided text or custom layout.
                    n.getBoundsInScreen(bounds)
                    val visible = n.isVisibleToUser && bounds.intersect(0, 0, width, height)
                    if (visible && ("heads_up" in id && "spacer" !in id || cls.contains("HeadsUp"))) evidence.headsUp()
                    if (SystemPanelLayout.notificationRow(id, cls)) {
                        if (visible) evidence.notificationCard(bounds.top.toDouble() / height, bounds.bottom.toDouble() / height)
                        continue
                    }
                    if (SystemPanelLayout.transient(id) || SystemPanelLayout.transient(cls)) continue
                    val owner = n.packageName?.toString()
                    if (owner != null && owner != "android" && !SystemPanelLayout.systemOwner(owner)) continue
                    if (visible) {
                        val top = bounds.top.toDouble() / height
                        val bottom = bounds.bottom.toDouble() / height
                        val seekBar = cls.endsWith("SeekBar")
                        val range = n.rangeInfo != null
                        val adjustable = seekBar || range && n.actionList.any { it.id == Node.AccessibilityAction.ACTION_SET_PROGRESS.id }
                        evidence.node(id, cls, top, bottom, adjustable)
                        if ("empty" in id || "no_notif" in id) evidence.emptyLabel(n.text ?: n.contentDescription, (top + bottom) / 2)
                        if (Build.VERSION.SDK_INT >= 28) {
                            evidence.pane(SystemPanelLayout.title(n.paneTitle))
                            if (n.isHeading) evidence.pane(SystemPanelLayout.title(n.contentDescription ?: n.text))
                        }
                        val slider = seekBar || range
                        if (n.isClickable || n.isCheckable || slider)
                            evidence.control(n.contentDescription ?: n.text, slider, (top + bottom) / 2)
                    }
                    for (i in 0 until minOf(n.childCount, 144 - fetched)) {
                        fetched++
                        n.getChild(i)?.let(queue::addLast)
                    }
                } finally { if (n !== root) n.recycle() }
            }
        } finally { while (queue.isNotEmpty()) queue.removeFirst().recycle() }
    }
}

/** One coalesced read and one settling read per burst. No polling between system events. */
internal class PanelChecks(private val post: (Runnable, Long) -> Unit, private val remove: (Runnable) -> Unit,
                           private val check: (Boolean) -> Unit) {
    constructor(handler: Handler, check: (Boolean) -> Unit) : this(
        { r, delay -> handler.postDelayed(r, delay) }, handler::removeCallbacks, check)

    private var queued = false
    private var settle = false
    private val run = Runnable { runCheck() }

    fun request() {
        settle = true
        if (!queued) enqueue(64)
    }

    fun confirm() { if (!queued) enqueue(100) }

    private fun enqueue(delay: Long) { queued = true; post(run, delay) }

    private fun runCheck() {
        queued = false
        val follow = settle
        settle = false
        check(false)
        if (follow && !queued) enqueue(180)
    }

    fun flush() {
        if (queued) { cancel(); check(true) }
    }

    fun cancel() { remove(run); queued = false; settle = false }
}

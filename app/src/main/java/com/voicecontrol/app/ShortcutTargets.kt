package com.voicecontrol.app

import android.content.ComponentName
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Window
import kotlin.math.abs
import kotlin.math.roundToInt

private fun label(value: CharSequence?) = value?.take(160)?.toString().orEmpty()

internal fun Node.privateEditor(): Boolean {
    if (isPassword) return true
    val variation = inputType and InputType.TYPE_MASK_VARIATION
    return when (inputType and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
    }
}

internal fun Node.editorValue(): String =
    if (Build.VERSION.SDK_INT >= 26 && isShowingHintText) "" else text?.toString().orEmpty()

internal class ShortcutTargets(private val service: VoiceControlService) {
    private var activityOwner = ""
    private var activityName = ""
    private val activityTypes = android.util.LruCache<ComponentName, Boolean>(32)
    private val windowOwners = android.util.LruCache<Int, String>(24)
    private val windowActivities = android.util.LruCache<Int, ComponentName>(24)

    fun windowChanged(e: AccessibilityEvent) {
        if (e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            if (Build.VERSION.SDK_INT >= 28 && e.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_REMOVED != 0) {
                windowOwners.remove(e.windowId)
                windowActivities.remove(e.windowId)
            }
            return
        }
        val owner = e.packageName?.toString() ?: return
        if (e.windowId >= 0 && owner != service.packageName) windowOwners.put(e.windowId, owner)
        val cls = e.className?.toString() ?: return
        if (owner == service.packageName || !cls.contains('.') || cls.startsWith("android.")) return
        if (windowActivities.get(e.windowId)?.let { it.packageName == owner && it.className == cls } == true &&
            activityOwner == owner && activityName == cls) return
        val component = ComponentName(owner, cls)
        val activity = activityTypes.get(component) ?: runCatching {
            service.packageManager.getActivityInfo(component, 0)
        }.isSuccess.also { activityTypes.put(component, it) }
        if (activity) {
            if (e.windowId >= 0) windowActivities.put(e.windowId, component)
            activityOwner = owner
            activityName = cls
        }
    }

    private fun activityFor(id: Int, owner: String) = windowActivities.get(id)?.takeIf { it.packageName == owner }?.className
        ?: if (activityOwner == owner) activityName else ""

    private fun appWindows() = service.readInteractiveWindows().filter {
        it.type == Window.TYPE_APPLICATION || it.type == Window.TYPE_SYSTEM
    }.sortedByDescending { it.layer }

    private fun page(w: Window, root: Node?): StepPage {
        val owner = root?.packageName?.toString() ?: windowOwners.get(w.id).orEmpty()
        return StepPage(owner, w.type, root?.className?.toString().orEmpty(), root?.viewIdResourceName.orEmpty(),
            activityFor(w.id, owner))
    }

    private fun box(r: Rect): FractionBox? {
        val (width,height) = service.shortcutScreenSize()
        if (!r.intersect(0,0,width,height) || r.isEmpty) return null
        return FractionBox(r.left.toDouble()/width, r.top.toDouble()/height, r.right.toDouble()/width, r.bottom.toDouble()/height)
    }

    fun pageFor(windowId: Int): StepPage? {
        val w = appWindows().firstOrNull { it.id == windowId } ?: return null
        val root = w.root
        return try { page(w, root).takeIf { it.owner.isNotBlank() } } finally { root?.recycle() }
    }

    data class Foreground(val owner: String, val screen: RecorderPage)
    fun changedActiveApp(previous: String): Foreground? {
        fun focusedApp() = foreground()?.takeIf { it.owner != previous &&
            it.owner != service.packageName && !SystemPanelLayout.systemOwner(it.owner) }
        val root = service.rootInActiveWindow ?: return focusedApp()
        try {
            val owner = root.packageName?.toString() ?: return null
            if (owner == previous) return null
            if (owner == service.packageName || SystemPanelLayout.systemOwner(owner)) return focusedApp()
            val window = root.window ?: return foreground(eventOwner = owner)
            return try {
                if (window.type != Window.TYPE_APPLICATION) null
                else Foreground(owner, RecorderPage(activityFor(root.windowId, owner), root.windowId, ""))
            } finally { window.recycle() }
        } finally { root.recycle() }
    }
    fun eventTitle(e: AccessibilityEvent): String {
        val pane = Build.VERSION.SDK_INT >= 28 && e.contentChangeTypes and
            (AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED or AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE) != 0
        if (!pane && e.className?.toString() != activityFor(e.windowId, e.packageName?.toString().orEmpty())) return ""
        return label(e.text.singleOrNull())
    }

    fun foreground(windowId: Int = -1, eventOwner: String? = null, eventTitle: String = ""): Foreground? {
        val windows = appWindows().filter { it.type == Window.TYPE_APPLICATION }
        val focused = windows.firstOrNull { it.isActive || it.isFocused }
        val w = focused ?: run {
            val (width, height) = service.shortcutScreenSize()
            service.shortcutWindowAt(width / 2, height / 2)?.takeIf { it.type == Window.TYPE_APPLICATION }
        } ?: return null
        if (windowId >= 0 && w.id != windowId) return null
        val root = w.root ?: return null
        try {
            val owner = root.packageName?.toString() ?: return null
            if (eventOwner != null && eventOwner != owner) return null
            val activity = activityFor(w.id, owner)
            var title = if (Build.VERSION.SDK_INT >= 28) label(root.paneTitle) else ""
            // Settings often reuses the same activity for several subpages.
            if (title.isEmpty()) for (id in arrayOf("$owner:id/action_bar_title", "android:id/action_bar_title",
                "$owner:id/toolbar_title", "$owner:id/collapsing_toolbar_title", "$owner:id/miuix_appcompat_action_bar_title")) {
                val nodes = root.findAccessibilityNodeInfosByViewId(id).orEmpty()
                try { title = nodes.firstOrNull { it.isVisibleToUser && !it.text.isNullOrBlank() }?.text?.toString().orEmpty() }
                finally { nodes.forEach { it.recycle() } }
                if (title.isNotEmpty()) break
            }
            return Foreground(owner, RecorderPage(activity, w.id, title.ifBlank { eventTitle }))
        } finally { root.recycle() }
    }

    fun visible(expected: StepPage): Boolean = appWindows().any { w ->
        val root = w.root
        try {
            val rect = Rect().also(w::getBoundsInScreen)
            expected.matches(page(w,root)) && service.shortcutWindowAt(rect.centerX(),rect.centerY())?.id == w.id
        } finally { root?.recycle() }
    }

    private fun snapshot(n: Node, w: Window, p: StepPage, justClicked: Boolean = false): StepTarget? {
        if (n.privateEditor() || (!justClicked && !n.isVisibleToUser) || n.packageName?.toString() != p.owner) return null
        val b = box(Rect().also(n::getBoundsInScreen)) ?: return null
        val wb = box(Rect().also(w::getBoundsInScreen)) ?: return null
        val parent = n.parent
        val parentId = try { parent?.viewIdResourceName.orEmpty() } finally { parent?.recycle() }
        val (width,height) = service.shortcutScreenSize()
        return StepTarget(p, n.viewIdResourceName.orEmpty(), if (n.isEditable) "" else label(n.text),
            label(n.contentDescription), n.className?.toString().orEmpty(), b, wb, width > height, parentId, isRange(n))
    }

    fun fromNode(n: Node, justClicked: Boolean): StepTarget? {
        val w = appWindows().firstOrNull { it.id == n.windowId } ?: return null
        val r = Rect().also(n::getBoundsInScreen)
        val front = service.shortcutWindowAt(r.centerX(), r.centerY())
        if (front?.id != w.id) {
            if (!justClicked || front == null) return null
            // The native click can already have opened a menu over its source before delivery.
            val covering = front.root ?: return null
            try { if (covering.packageName != n.packageName) return null } finally { covering.recycle() }
        }
        val root = w.root ?: return null
        return try { snapshot(n, w, page(w, root), justClicked) } finally { root.recycle() }
    }

    private fun walk(root: Node, allowed: (Node) -> Boolean, visit: (Node,Int) -> Unit) {
        var budget = 900
        fun descend(n: Node, depth: Int) {
            if (--budget < 0 || depth > 40 || !n.isVisibleToUser || !allowed(n)) return
            visit(n,depth)
            for (i in 0 until n.childCount) {
                if (budget <= 0) break
                val child = n.getChild(i) ?: continue
                try { descend(child,depth+1) } finally { child.recycle() }
            }
        }
        descend(root,0)
    }

    private fun isRange(n: Node): Boolean {
        val kind = n.className?.toString().orEmpty()
        val id = n.viewIdResourceName?.substringAfterLast('/').orEmpty()
        return n.rangeInfo != null || kind.endsWith("SeekBar") || kind.endsWith("Slider") ||
            id.endsWith("seekbar", ignoreCase = true) || id.endsWith("_slider")
    }

    fun at(x: Int, y: Int): StepTarget? {
        val w = service.shortcutWindowAt(x,y) ?: return null
        val root = w.root
        var best: Node? = null
        var level = -1
        var privateField = false
        var range = false
        return try {
            val page = page(w,root)
            if (page.owner.isBlank() || page.owner == service.packageName) return null
            if (root != null) walk(root, { Rect().also(it::getBoundsInScreen).contains(x,y) }) { n,depth ->
                if (n.privateEditor()) privateField = true
                if (isRange(n)) range = true
                if (depth >= level) {
                    best?.recycle()
                    best = Node.obtain(n)
                    level = depth
                }
            }
            if (privateField) return null
            best?.let { return snapshot(it, w, page)?.let { hit -> if (range) hit.copy(range = true) else hit } }
            val b = box(Rect().also(w::getBoundsInScreen)) ?: return null
            val (sw, sh) = service.shortcutScreenSize()
            StepTarget(page, "", "", "", "", b, b, sw > sh)
        } finally { best?.recycle(); root?.recycle() }
    }

    data class Hit(val x: Int, val y: Int, val bounds: Rect, val windowId: Int)
    private fun pixels(b: FractionBox): Rect {
        val (w,h) = service.shortcutScreenSize()
        return Rect((b.left*w).roundToInt(),(b.top*h).roundToInt(),(b.right*w).roundToInt(),(b.bottom*h).roundToInt())
    }
    private fun resolve(action: RecordedAction, anchor: TracePoint?, perform: ((Node) -> Boolean)?): Hit? {
        val t = action.target
        val original = pixels(t.box)
        for (w in appWindows()) {
            val root = w.root
            var best: Node? = null
            var bestScore = 0
            var bestDistance = Long.MAX_VALUE
            var tied = false
            try {
                if (!t.page.matches(page(w,root))) continue
                if (root != null) walk(root, { !it.privateEditor() }) { n,_ ->
                    if (!n.isEnabled || n.className?.toString() != t.kind) return@walk
                    if (action.kind == RecordedKind.INPUT && !n.isEditable) return@walk
                    val r = Rect().also(n::getBoundsInScreen)
                    if (r.isEmpty) return@walk
                    var score = 0
                    if (t.id.isNotEmpty() && t.id == n.viewIdResourceName) score += 4
                    if (t.text.isNotEmpty()) {
                        if (!t.matchesLabel(t.text, label(n.text))) return@walk
                        score += 5
                    }
                    if (t.desc.isNotEmpty()) {
                        if (!t.matchesLabel(t.desc, label(n.contentDescription))) return@walk
                        score += 5
                    }
                    if (score == 0) return@walk
                    if (t.parentId.isNotEmpty()) {
                        val parent = n.parent
                        try { if (parent?.viewIdResourceName == t.parentId) score++ } finally { parent?.recycle() }
                    }
                    val distance = abs(r.centerX().toLong()-original.centerX()) + abs(r.centerY().toLong()-original.centerY())
                    if (score > bestScore || score == bestScore && distance < bestDistance) {
                        best?.recycle()
                        best = Node.obtain(n)
                        bestScore = score
                        bestDistance = distance
                        tied = false
                    } else if (score == bestScore && distance == bestDistance) tied = true
                }
                if (tied) return null
                val n = best
                val bounds = if (n != null) Rect().also(n::getBoundsInScreen) else original
                val (sw,sh) = service.shortcutScreenSize()
                if (n == null && (t.landscape != (sw > sh) || t.windowBox != box(Rect().also(w::getBoundsInScreen)))) continue
                val x = if (anchor == null) bounds.centerX() else
                    (bounds.left + ((anchor.x * (sw-1) - original.left) / original.width().coerceAtLeast(1)) * bounds.width()).roundToInt()
                val y = if (anchor == null) bounds.centerY() else
                    (bounds.top + ((anchor.y * (sh-1) - original.top) / original.height().coerceAtLeast(1)) * bounds.height()).roundToInt()
                if (service.shortcutWindowAt(x,y)?.id != w.id) continue
                if (n == null) {
                    val actual = at(x,y) ?: continue
                    if (actual.kind != t.kind || !t.labelsAgree(actual) ||
                        (t.id.isNotEmpty() && t.id != actual.id) ||
                        (t.parentId.isNotEmpty() && t.parentId != actual.parentId)) continue
                }
                if (perform != null) {
                    if (n == null) {
                        // A position-only click uses the physical gesture path. Editing requires an actual editor.
                        if (action.kind != RecordedKind.INPUT || root == null) return null
                        var applied = false
                        walk(root, { !it.privateEditor() && Rect().also(it::getBoundsInScreen).contains(x,y) }) { field,_ ->
                            if (!applied && field.isEditable && field.className?.toString() == t.kind) applied = perform(field)
                        }
                        if (!applied) return null
                    } else if (!perform(n)) return null
                }
                return Hit(x,y,bounds,w.id)
            } finally { best?.recycle(); root?.recycle() }
        }
        return null
    }
    fun locate(a: RecordedAction, anchor: TracePoint? = a.path.firstOrNull()) = resolve(a, anchor, null)
    fun click(a: RecordedAction): Boolean = resolve(a, a.path.firstOrNull()) { n ->
        when (a.kind) {
            RecordedKind.TAP -> n.isClickable && n.performAction(Node.ACTION_CLICK)
            RecordedKind.LONG_PRESS -> n.isLongClickable && n.performAction(Node.ACTION_LONG_CLICK)
            else -> false
        }
    } != null
    fun edit(a: RecordedAction): Boolean = resolve(a, null) { n ->
        if (!n.isEditable || n.privateEditor() || !n.isFocused) return@resolve false
        val value = a.edit?.applyTo(n.editorValue()) ?: return@resolve false
        val args = Bundle().apply { putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value) }
        n.performAction(Node.ACTION_SET_TEXT,args)
    } != null
}

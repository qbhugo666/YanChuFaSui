package com.voicecontrol.app

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo as Node

/**
 * 2026-12-21 控制中心可能覆盖在仍有焦点的应用上。只读已确认的 SystemUI 面板，
 * 不向模型发送通知或背景应用。等待期间可以重读按钮，打开面板和点击各只派发一次。
 */
internal class LabPanelTask(
    private val service: VoiceControlService,
    private val request: LabPanel.Request,
    private val initial: Int?,
    private val live: () -> Boolean,
    private val allowAction: () -> Boolean,
    private val actionDelay: () -> Long,
    private val result: (String) -> Unit
) : LabJob {
    companion object {
        fun current(service: VoiceControlService): Int? = runCatching {
            val scene = SystemPanelWindows(service).read() as? PanelScene.Open
            scene?.windowId?.takeIf { scene.action == ShortcutStep.SystemAction.CONTROLS }
        }.getOrNull()
    }

    override val speech = LabSpeechHold()
    var dispatched = false
        private set
    private val handler = Handler(Looper.getMainLooper())
    private var window = initial
    private var ended = false
    private var sentOpen = false
    private val origin = VoiceControlService.motionPage()
    private val started = SystemClock.elapsedRealtime()

    override fun start() { schedule(0) }
    override fun cancel() {
        ended = true
        handler.removeCallbacksAndMessages(null)
    }
    private fun stop(message: String) {
        if (ended) return
        cancel()
        result(message)
    }

    private fun ready() = !ended && live() && VoiceControlService.labService() === service &&
        LabSettings.aiEnabled(service)

    private fun schedule(delay: Long) {
        if (!ended) handler.postDelayed({
            if (ended) return@postDelayed
            try { inspect() } catch (_: Exception) { stop("暂时读不到控制中心") }
        },delay)
    }

    private fun inspect() {
        val now = SystemClock.elapsedRealtime()
        if (!ready()) return stop("已停止操作")
        if (now-started >= 3500) return stop("打开控制中心超时")
        val pause = maxOf(speech.remaining(now),actionDelay())
        if (pause > 0) return schedule(pause.coerceAtMost(3500))
        val id = current(service)
        if (window != null && window != id) return stop("控制中心已变化（未点击）")
        if (id == null) {
            if (sentOpen) return schedule(160)
            if (!request.open || origin == null || origin !== VoiceControlService.motionPage() ||
                !ready() || !allowAction() || !VoiceControlService.execute("show_quick_settings"))
                return stop("未能打开控制中心")
            sentOpen = true
            VoiceControlService.assistantMessage("正在打开控制中心")
            return schedule(320)
        }
        window = id
        val target = request.target
        if (!request.read && target == null) {
            dispatched = true
            return stop("控制中心已打开")
        }
        val page = VoiceControlService.motionPage()
        val tiles = tiles(id)
        if (request.read) return stop(LabPanel.summary(tiles))
        if (target == null) return stop("控制中心已打开")
        val hits = LabPanel.targets(tiles,target)
        if (hits.isEmpty()) {
            if (sentOpen && now-started < 1250) return schedule(220)
            return stop("未找到「$target」\n请展开面板后重试")
        }
        val tile = hits.singleOrNull() ?: return stop("找到多个「$target」\n请按编号选择")
        if (tile.on && (request.enable || target == LabPanel.RECORD))
            return stop("「$target」已开启")
        if (page == null || page !== VoiceControlService.motionPage() || !ready() ||
            !exposed(id,tile) || speech.remaining(SystemClock.elapsedRealtime()) > 0 || !allowAction())
            return stop("页面已变化（未点击）")
        val sent = VoiceControlService.tapAtPoint(tile.x.toFloat(),tile.y.toFloat())
        dispatched = sent
        stop(when {
            !sent -> "未能点击「$target」"
            target == LabPanel.RECORD -> "已点击录屏入口\n如有系统提示请确认"
            else -> "点击「$target」"
        })
    }

    private fun exposed(id: Int, tile: LabPanel.Tile): Boolean {
        val top = service.shortcutWindowAt(tile.x,tile.y) ?: return false
        return try { top.id == id } finally { top.recycle() }
    }

    private fun tiles(id: Int): List<LabPanel.Tile> {
        val windows = service.readInteractiveWindows()
        val root = try { windows.firstOrNull { it.id == id }?.root ?: service.rootInActiveWindow }
            finally { windows.forEach { it.recycle() } } ?: return emptyList()
        val (width,height) = service.shortcutScreenSize()
        val found = mutableListOf<LabPanel.Tile>()
        var visited = 0
        fun visit(node: Node, parent: Rect?, parentOn: Boolean, depth: Int) {
            if (++visited > 240 || depth > 28 || node.windowId != id || node.isPassword || node.isEditable) return
            val owner = node.packageName?.toString()
            val key = node.viewIdResourceName.orEmpty().substringAfterLast('/')
            val role = node.className?.toString().orEmpty()
            val kind = LabPanel.kind(owner,key,role,node.isClickable,node.isCheckable,parent != null)
            if (kind == LabPanel.NodeKind.SKIP) return
            var box = parent
            var on = parentOn
            if (kind != LabPanel.NodeKind.CONTAINER && node.isVisibleToUser && node.isEnabled) {
                // HyperOS 可能给图标标注 Button/Switch 却标记为不可点。使用该控件本身的可见范围。
                val bounds = Rect().also(node::getBoundsInScreen)
                if (bounds.intersect(0,0,width,height) && bounds.width() < width * .85 &&
                    bounds.height() < height * .25) {
                    if (kind == LabPanel.NodeKind.TILE) { box = bounds; on = false }
                    val hit = box
                    if (hit != null && hit.contains(bounds.centerX(),bounds.centerY())) {
                        val labels = listOfNotNull(node.contentDescription?.toString(),node.text?.toString())
                        on = on || node.isChecked || labels.any(LabPanel::active)
                        val names = labels.mapNotNull(LabPanel::name).toMutableSet()
                        if (LabPanel.recordById(key)) names += LabPanel.RECORD
                        for (name in names) found += LabPanel.Tile(name,hit.centerX(),hit.centerY(),on)
                    }
                }
            }
            for (i in 0 until node.childCount) {
                if (visited >= 240) break
                val child = node.getChild(i) ?: continue
                try { visit(child,box,on,depth+1) } finally { child.recycle() }
            }
        }
        try {
            if (LabPanel.panelRoot(id,root.windowId,root.packageName?.toString())) visit(root,null,false,0)
        } finally { root.recycle() }
        return found
    }
}

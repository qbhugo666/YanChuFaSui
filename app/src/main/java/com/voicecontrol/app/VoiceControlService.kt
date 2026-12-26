package com.voicecontrol.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.icu.text.BreakIterator
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.voicecontrol.app.SliderControl.Result as SliderResult
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 无障碍服务：执行语音命令对应的屏幕动作（滑动、全局导航），并提供跨应用悬浮反馈：
 *   1. 顶部状态横条 —— 显示「正在聆听 / 识别文字 / 正在执行」；
 *   2. 蓝色圆球动画 —— 滑动时沿滑动方向移动，让用户实时看到手势正在发生。
 *
 * 悬浮层用 TYPE_ACCESSIBILITY_OVERLAY：无需额外「悬浮窗」授权，无障碍服务开启即生效。
 */
open class VoiceControlService : AccessibilityService() {

    companion object {
        internal fun keyboardVisible(): Boolean =
            instance?.readInteractiveWindows()?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true

        internal fun currentKeyboardEditor(): KeyboardEditor? = instance?.keyboardEditor()

        internal fun insertWithKeyboard(editor: KeyboardEditor, content: String): Boolean {
            val service = instance ?: return false
            if (Build.VERSION.SDK_INT < 33 || service.keyboardEditor() != editor) return false
            val connection = service.inputMethod?.currentInputConnection ?: return false
            return runCatching { connection.commitText(content, 1, null); true }.getOrDefault(false)
        }
        private const val TAG = "VoiceControlService"

        // 内容页沿屏幕短边 40% 的距离轻扫，380ms。
        private const val SWIPE_GESTURE_MS = 380L

        // 系统页（桌面等）滑动时长：压在长按阈值之下，防误入桌面编辑模式
        private const val SYSTEM_SWIPE_MS = 280L

        // 摇移手势总时长（毫秒）：520ms 慢拖短边 16% → 抬指速度≈370px/s，几乎无惯性，精准停住
        private const val NUDGE_GESTURE_MS = 520L

        // 双指捏合手势总时长（毫秒）：看图片/网页的捏合缩放，匀速不惯性
        private const val PINCH_GESTURE_MS = 500L

        // 流光胶囊到达终点后的原地余晖时长（毫秒）；前段与真实手势完全同步
        private const val AFTERGLOW_MS = 140L

        // 无障碍树遍历防御上限：避免异常深/大的树导致遍历过慢
        private const val MAX_TREE_DEPTH = 64
        private const val MAX_TREE_NODES = 2000
        private const val MAX_NUMBER_POPUPS = 4
        private const val MAX_POPUP_TREE_VISITS = 256

        // 点击手势时长（毫秒）
        private const val TAP_DURATION_MS = 60L

        // 长按手势时长（毫秒）：同一点按住不动，系统识别为长按
        // 长按手势时长：2026-09-30 起公开——VoiceService 的重复回放间隔以它为安全串行依据
        const val LONG_PRESS_DURATION_MS = 650L

        // 双击两次点击之间的间隔（毫秒）
        private const val DOUBLE_TAP_GAP_MS = 80L

        // 网格：列数 × 行数（竖屏 3×4 = 12 格）
        const val GRID_COLS = 3
        const val GRID_ROWS = 4

        /**
         * 网格第 number 格中心的**归一化**坐标（相对当前网格区域，0~1）——生产共用几何来源。
         * 2026-09-30 网格误点修复：doTapGridCell/doLongPressGridCell 的行号此前误用
         * GRID_ROWS(4)——3 列网格按行填充，进位应是列数 GRID_COLS(3)；旧行号让「点击第 4 格」
         * 落到第一行第一列（=第 1 格位置）的真机误点。doZoomGrid 一直用 GRID_COLS（正确，
         * 未动），点击/长按格与它对齐。纯函数（无 Android 依赖），JVM 全格验证 1~12。
         */
        fun gridCellCenterNormalized(number: Int, cols: Int = GRID_COLS, rows: Int = GRID_ROWS): Pair<Float, Float> {
            val area = VoiceGrid.Page(VoiceGrid(cols, rows)).cell(number)
            return area.x to area.y
        }

        // 媒体音量安全上限（百分比）。用户亲自定的安全设计，与看门狗同级，不可动：
        // 真实事故（2026 年）：抖音外放被误识别成「增加音量」循环加满 100%，
        // 声音更大→误识别更多→彻底失控，无法唤醒小爱也无法退出，只能等家人。
        // 80% 硬顶让这个失控循环有天花板；配合命令冷却与熔断，循环最多几秒就被掐断。
        const val VOLUME_CAP_PERCENT = 80

        @Volatile
        private var instance: VoiceControlService? = null
        internal val shortcuts get() = instance?.shortcutController
        internal fun cancelSwipeCheck() { instance?.swipeFallback?.reset() }
        internal fun motionPage(): Any? = instance?.motionPage
        internal fun labService(): VoiceControlService? = instance

        /** 供识别服务调用：执行某个动作标识，返回是否成功派发。无障碍服务未开启时返回 false。 */
        fun execute(action: String, utteranceId: String = ""): Boolean {
            val svc = instance ?: return false
            tapHitGridCenter = false   // 每次执行前清信号（v0.57.21，tap 网格路径同步置位）
            fun dispatch() = svc.performAction(action).also { ok ->
                if (ok && svc.shortcutController.acceptsVoiceSteps) svc.shortcutController.systemDispatched(action)
            }
            if (action != "take_screenshot" || Build.VERSION.SDK_INT < 28 || !sessionActive) return dispatch()
            val bar = svc.islandBar ?: return dispatch()
            // 语音、绑定、助手、重复共用同一入口。只在真正派发时安排编号补读。
            return bar.screenshot(
                send = { sessionActive && instance === svc && svc.islandBar === bar && dispatch() },
                rejected = {
                    if (utteranceId.isNotBlank()) {
                        UsageLog.updateOutcome(utteranceId, FeedbackText.outcome(FeedbackText.command(action), false))
                    }
                    if (sessionActive && svc.islandBar === bar) {
                        bar.update("截屏未执行", tone = CapsuleFeedback.Tone.AMBER)
                    }
                }
            )
        }

        /** 无障碍服务是否已连接（已开启） */
        fun isReady(): Boolean = instance != null

        /** 声音候选与界面文字冲突时保留屏幕原名。查询失败也不代点。 */
        internal fun noVisibleTextConflict(word: String): Boolean = runCatching {
            val root = instance?.rootInActiveWindow ?: return false
            try {
                val nodes = root.findAccessibilityNodeInfosByText(word) ?: return false
                try { nodes.none { it.isVisibleToUser } }
                finally { nodes.forEach { it.recycle() } }
            } finally { root.recycle() }
        }.getOrDefault(false)

        /** 显示顶部横条（会话开始） */
        fun showBar(onRestore: Runnable) {
            restoreBar = onRestore
            sessionActive = true
            instance?.doShowBar()
        }

        /** 隐藏顶部横条（会话结束） */
        fun hideBar() {
            sessionActive = false
            restoreBar = null
            instance?.shortcutController?.stop()
            instance?.doHideBar()
        }

        /** 会话是否进行中：横条可见性的唯一依据（横条是会话的镜子，不是无障碍服务的镜子） */
        @Volatile
        private var sessionActive = false
        @Volatile private var restoreBar: Runnable? = null

        internal fun showVoiceLevel(level: Float) {
            if (sessionActive) instance?.islandBar?.showVoiceLevel(level)
        }

        internal fun setBarStatus(text: String?) = instance?.islandBar?.update(text, persistent = true)
        internal fun warnBar(text: String, persistent: Boolean = false, critical: Boolean = false) =
            instance?.islandBar?.update(text, persistent, if (critical) CapsuleFeedback.Tone.RED else CapsuleFeedback.Tone.AMBER)

        internal fun assistantMessage(text: String, question: Boolean = false) {
            if (sessionActive) instance?.islandBar?.assistantMessage(text, question)
        }

        /** 更新顶部横条文字 */
        fun updateBar(text: String) = instance?.doUpdateBar(text)

        /** 显示编号网格（第①步：给屏幕上可点击元素标数字） */
        fun showLabels() = instance?.doShowLabels()

        /** 听写落笔（v0.40.0）：把识别原文插入当前输入框光标处（小米式短听写） */
        fun textInsert(content: String): Boolean {
            val svc = instance ?: return false
            svc.actionLabelRefresh.cancel()
            return svc.textInsert(content)
        }

        internal fun deleteCharacters(count: Int): Boolean {
            val svc = instance ?: return false
            svc.actionLabelRefresh.cancel()
            return svc.deleteCharacters(count)
        }

        internal fun replaceEditableText(find: String, replacement: String,
                                         correct: (String) -> String = { it }): String? {
            val svc = instance ?: return null
            svc.actionLabelRefresh.cancel()
            return svc.replaceEditableText(find, replacement, correct)
        }

        internal fun moveEditableCursor(characters: Int): Boolean {
            val svc = instance ?: return false
            svc.actionLabelRefresh.cancel()
            return svc.moveEditableCursor(characters)
        }

        /** 屏幕上有「用户可交互的输入框」吗（v0.57.10 听写触发前置：严格版，可见+可聚焦+可编辑） */
        fun hasVisibleEditable(): Boolean {
            val svc = instance ?: return false
            return svc.hasVisibleEditable()
        }

        /** 光标声音救回资格：只读焦点，不会主动聚焦页面上的任意搜索框。 */
        internal fun hasFocusedEditableForCursor(): Boolean {
            val n = instance?.focusedCursorNode() ?: return false
            return try { true } finally { runCatching { n.recycle() } }
        }

        internal fun executeFocusedEdit(action: String): Boolean {
            cancelPendingLabelRefresh()
            val service = instance ?: return false
            return when (action) {
                "text_cursor_left" -> service.moveFocusedCursor(-1)
                "text_cursor_right" -> service.moveFocusedCursor(1)
                "text_delete", "text_clear" -> {
                    // 补听和随后的显式重复都只能修改此刻有光标的节点，不能退到页面第一个输入框。
                    val field = service.focusedCursorNode() ?: return false
                    try {
                        if (field.isPassword) return false
                        if (action == "text_delete") service.textDeleteBackward(field) else service.textClear(field)
                    } finally {
                        runCatching { field.recycle() }
                    }
                }
                else -> false
            }
        }

        /** 进入听写时撤销上个操作遗留的补读，不改变原有页面变化刷新。 */
        fun cancelPendingLabelRefresh() = instance?.actionLabelRefresh?.cancel()

        /** 输入框文本操作探针（开发期诊断，商用前移除） */
        fun textProbe(): Boolean {
            val svc = instance ?: return false
            Thread {
                runCatching { svc.runTextProbe() }
            }.start()
            return true
        }

        /** 隐藏编号网格 */
        fun hideLabels() = instance?.doHideLabels()

        /** 点击第 number 个可点击元素（编号点击） */
        fun tapLabel(number: Int): Boolean {
            val svc = instance ?: return false
            return svc.doTapLabel(number)
        }

        /** 根据屏幕文字点击：说「抖音」/「打开抖音」→ 点当前页面「抖音」那个元素（当前页面没有则不响应） */
        fun tapText(target: String): Boolean {
            val svc = instance ?: return false
            return svc.doTapText(target)
        }

        internal fun tapTextDetailed(target: String): SilentCommandRecovery.TextTapStatus =
            instance?.doTapTextDetailed(target) ?: SilentCommandRecovery.TextTapStatus.UNAVAILABLE

        // 最近一次文字点击的落点（v0.55）：供「重复一次」复点同一位置；仅成功时写入
        @Volatile
        var lastTextTapPoint: Pair<Float, Float>? = null

        // 最近一次长按（编号/文字/屏幕中心）的落点（2026-09-30）：长按类动作成功后
        // 「重复一次」回放同一点位——此前长按编号/文字/待命成功后不登记，重复会误放
        // 更早的动作。与 lastTextTapPoint 同款「目标确定即登记」语义。
        @Volatile
        var lastLongPressPoint: Pair<Float, Float>? = null

        /** 长按第 number 个可点击元素（编号模式：显示编号后说「长按 1」） */
        fun longPressLabel(number: Int): Boolean {
            val svc = instance ?: return false
            return svc.doLongPressLabel(number)
        }

        /** 根据屏幕文字长按：说「长按抖音」→ 长按当前页面「抖音」那个元素（当前页面没有则不响应） */
        fun longPressText(target: String): Boolean {
            val svc = instance ?: return false
            return svc.doLongPressText(target)
        }

        /** 长按屏幕正中间（长按待命模式下说「中间」时调用） */
        fun longPressCenter(): Boolean {
            val svc = instance ?: return false
            return svc.doLongPressCenter()
        }

        /** 显示网格（从全屏开始，逐级缩小定位） */
        fun showGrid() = instance?.doShowGrid()

        /** 缩放到第 number 格（把该格放大为新的网格，不是点击） */
        fun zoomGrid(number: Int): Boolean {
            val svc = instance ?: return false
            return svc.doZoomGrid(number)
        }

        /** 点击当前网格中心（定位完成后真正点击）：主线程同步派发，返回=手势派发结果 */
        fun tapGridCenter(): Boolean {
            val svc = instance ?: return false
            return svc.doTapGridCenter()
        }

        /** 点击第 number 格（网格模式一步式点击，不是缩放） */
        fun tapGridCell(number: Int): Boolean {
            val svc = instance ?: return false
            return svc.doTapGridCell(number)
        }

        /** 最近一次网格点击的屏幕落点（供「重复」回放同一点位） */
        @Volatile
        var lastGridTapPoint: Pair<Float, Float>? = null
            private set

        /** 本次 tap 是否点中网格格心（v0.57.21：execute 前清，tap 网格路径同步置位；
         *  识别层据此把「轻点」记成点位动作，「重复」原位回放） */
        @Volatile
        var tapHitGridCenter: Boolean = false
            private set

        /** 在指定屏幕坐标点击（供「重复」回放网格点击） */
        fun tapAtPoint(x: Float, y: Float): Boolean {
            val svc = instance ?: return false
            return svc.tapAt(x, y)
        }

        /** 在指定屏幕坐标长按（v0.57.19 供「重复」回放网格长按） */
        fun longPressAtPoint(x: Float, y: Float): Boolean {
            val svc = instance ?: return false
            return svc.longPressAt(x, y)
        }

        /** 长按第 number 格中心，保留当前网格。 */
        fun longPressGridCell(number: Int): Boolean {
            val svc = instance ?: return false
            return svc.doLongPressGridCell(number)
        }

        /** 隐藏网格 */
        fun hideGrid() = instance?.doHideGrid()

        /** 网格是否正在显示（供识别层判断：显示中数字优先按网格处理） */
        internal fun gridSnapshot(): VoiceGrid.Page? = instance?.gridPage
        fun isGridShowing(): Boolean = gridSnapshot() != null
        internal fun gridAtMinimum() = instance?.let {
            it.gridOverlayView?.pointOnly == true || it.gridPage?.atLastLevel == true
        } == true

        internal fun gridCellCount() = gridSnapshot()?.shape?.count ?: VoiceGrid.DEFAULT.count
        internal fun layoutGrid(request: VoiceGrid.Request) = instance?.doLayoutGrid(request)

        /** 动作附加提示（如「已达安全上限」「桌面不支持摇移」）；识别层取走即清空，null=无附加提示 */
        fun consumeActionNote(): String? {
            val svc = instance ?: return null
            val n = svc.actionNote
            svc.actionNote = null
            return n
        }

        /** 编号浮层是否正在显示（供识别层判断：显示中纯数字直接点编号） */
        fun isLabelsVisible(): Boolean = instance?.labelsVisible == true

        /** 与屏幕绘制和 labelCenter 执行共用同一份快照，不为候选恢复另行遍历页面。 */
        fun visibleLabelCount(): Int? = instance?.let { svc ->
            if (svc.labelsVisible && svc.labelsOverlayView != null && svc.labelTargets.isNotEmpty())
                svc.labelTargets.size else null
        }

        /** 不重新遍历目标；识别线程读取主线程发布的不可变绘制快照。 */
        internal fun numberReviewSnapshot(): NumberReviewContext.Snapshot? =
            instance?.let { if (it.labelsVisible) it.numberSnapshot else null }

        internal fun adjustSlider(plan: CommandRouting.Decision.AdjustSlider,
                                  heard: NumberReviewContext.Snapshot?, permit: (Boolean) -> Boolean): SliderResult {
            val service = instance ?: return SliderResult.DISCONNECTED
            return runCatching { service.doAdjustSlider(plan, heard, permit) }.getOrDefault(SliderResult.FAILED)
        }
    }

    private var windowManager: WindowManager? = null
    @Volatile private var islandBar: IslandBar? = null
    private var labelsOverlayView: View? = null
    private var gridOverlayView: GridOverlayView? = null
    @Volatile private var gridPage: VoiceGrid.Page? = null
    @Volatile private var labelsVisible = false

    // 「显示编号」快照：屏幕上画着的编号 → 元素屏幕矩形。点击/长按优先按它定位——
    // 所见即所点。2026-09-14 抖音真机实锤：信息流元素实时增删，点时重新遍历会错位/越界
    // （显示时 25+ 个、53 秒后只剩 8 个 → 明明画着 28 号却报「没有编号」）
    private var labelTargets: List<LabelTarget> = emptyList()
    @Volatile private var numberSnapshot: NumberReviewContext.Snapshot? = null

    // 动作附加提示（音量上限、桌面不支持摇移等），由 performAction/nudgeCommand 写入、
    // 识别层经 consumeActionNote 取走并清空
    @Volatile
    var actionNote: String? = null
        private set

    // 主线程 Handler：所有悬浮层 UI 操作（addView/动画/移除）都必须切到主线程
    private val mainHandler = Handler(Looper.getMainLooper())
    private val shortcutController by lazy { ShortcutController(this) }

    private var originalDemoEvents: Int? = null
    private var originalNotificationTimeout = 0L
    internal fun listenForDemoClicks(on: Boolean) {
        val info = serviceInfo
        val demoEvents = AccessibilityEvent.TYPE_VIEW_CLICKED or AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or AccessibilityEvent.TYPE_VIEW_FOCUSED
        if (on) {
            if (originalDemoEvents != null) return
            originalDemoEvents = info.eventTypes and demoEvents
            originalNotificationTimeout = info.notificationTimeout
            info.eventTypes = info.eventTypes or demoEvents
            // A positive timeout can replace two consecutive clicks/edits with only the last event.
            info.notificationTimeout = 0
        } else {
            val original = originalDemoEvents ?: return
            info.eventTypes = (info.eventTypes and demoEvents.inv()) or original
            info.notificationTimeout = originalNotificationTimeout
            originalDemoEvents = null
        }
        serviceInfo = info
    }

    internal fun shortcutWindowAt(x: Int, y: Int): AccessibilityWindowInfo? {
        val window = readInteractiveWindows().filter {
            it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                Rect().also(it::getBoundsInScreen).contains(x, y)
        }.maxByOrNull { it.layer } ?: return null
        return window.takeIf { it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
    }

    internal fun shortcutLabelAt(x: Int, y: Int): String? {
        val root = shortcutWindowAt(x, y)?.root ?: return null
        val labels = mutableListOf<String>()
        var visits = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (++visits > 160 || depth > 24 || !node.isVisibleToUser || node.isPassword || node.isEditable) return
            if (!Rect().also(node::getBoundsInScreen).contains(x, y)) return
            sequenceOf(node.text, node.contentDescription).mapNotNull { it?.toString()?.trim() }
                .firstOrNull { it.length in 1..80 }?.let(labels::add)
            for (i in 0 until node.childCount) {
                if (visits >= 160) break
                val child = node.getChild(i) ?: continue
                try { visit(child, depth + 1) } finally { child.recycle() }
            }
        }
        try { visit(root, 0) } finally { root.recycle() }
        val tolerance = dp(36)
        return labels.asReversed().distinct().take(3).firstOrNull { label ->
            shortcutTextPoint(label)?.let { kotlin.math.abs(x - it.first) <= tolerance &&
                kotlin.math.abs(y - it.second) <= tolerance } == true
        }
    }

    internal fun shortcutTextPoint(label: String): Pair<Int, Int>? {
        val hit = textCenter(label) ?: return null
        val windowId = hit.popup?.id ?: rootInActiveWindow?.windowId ?: return null
        val (x, y) = hit.point
        return (x.toInt() to y.toInt()).takeIf { shortcutPointExposed(windowId, it.first, it.second) }
    }

    private fun shortcutPointExposed(windowId: Int, x: Int, y: Int): Boolean {
        val interactive = readInteractiveWindows()
        val layer = interactive.firstOrNull { it.id == windowId }?.layer ?: return false
        return interactive.none { it.layer > layer && it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
            Rect().also(it::getBoundsInScreen).contains(x, y) }
    }

    internal fun shortcutButtonPoint(step: ShortcutStep.ButtonAt): Pair<Int, Int>? {
        if (shortcutScreenSize() != (step.width to step.height)) return null
        if (step.kind == "@anchor") return (step.x to step.y).takeIf { shortcutAnchor(step.x, step.y) == step.id }
        val root = rootInActiveWindow ?: return null
        var found = false
        var visits = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (++visits > 256 || depth > 32 || !node.isVisibleToUser || node.isEditable || node.isPassword) return
            val rect = Rect().also(node::getBoundsInScreen)
            if (!rect.contains(step.x, step.y)) return
            if (node.isEnabled && node.className?.toString() == step.kind &&
                node.viewIdResourceName.orEmpty() == step.id && rect.centerX() == step.x && rect.centerY() == step.y) {
                found = true
                return
            }
            for (i in 0 until node.childCount) {
                if (found || visits >= 256) break
                val child = node.getChild(i) ?: continue
                try { visit(child, depth + 1) } finally { child.recycle() }
            }
        }
        return try {
            if (root.packageName?.toString() != step.owner || !shortcutPointExposed(root.windowId, step.x, step.y)) null
            else { visit(root, 0); (step.x to step.y).takeIf { found } }
        } finally { root.recycle() }
    }
    internal fun shortcutScreenSize() = realScreenRect().let { it.width().toInt() to it.height().toInt() }
    internal fun shortcutGestureFinished() { actionLabelRefresh.onDispatched(true) }
    internal fun shortcutGridPoint(): Pair<Int, Int>? {
        val grid = gridOverlayView ?: return null
        if (gridPage == null || grid.width <= 0 || grid.height <= 0) return null
        return currentTapPoint()?.let { it.first.toInt() to it.second.toInt() }
    }

    // Compare a named control beneath the start point, including its bounds. Never replay
    // an absolute drag on a splash screen or a differently sized control.
    internal fun shortcutAnchor(x: Int, y: Int): String? {
        val root = shortcutWindowAt(x, y)?.root ?: return null
        val screen = realScreenRect()
        val region = Rect()
        var anchor: String? = null
        var path = 1
        var privateField = false
        var visits = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (++visits > 160 || depth > 24 || !node.isVisibleToUser) return
            node.getBoundsInScreen(region)
            if (!region.contains(x, y)) return
            if (node.isPassword || node.isEditable) { privateField = true; return }
            path = 31 * path + listOf(node.className?.toString(), node.viewIdResourceName,
                region.flattenToString(), node.childCount).hashCode()
            val id = node.viewIdResourceName ?: node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
                ?.hashCode()?.toString() ?: node.text?.toString()?.takeIf { it.isNotBlank() }?.hashCode()?.toString()
            if (!id.isNullOrBlank() && region.width().toLong() * region.height() < screen.width() * screen.height() * .85f)
                anchor = "${node.packageName}|${node.className}|$id|${region.flattenToString()}"
            for (i in 0 until node.childCount) {
                if (visits >= 160) break
                val child = node.getChild(i) ?: continue
                try { visit(child, depth + 1) } finally { child.recycle() }
            }
        }
        try {
            if (!shortcutPointExposed(root.windowId, x, y)) return null
            visit(root, 0)
            if (privateField) return null
            if (anchor == null && visits > 0) anchor = "layout|${root.packageName}|$path"
        } finally { root.recycle() }
        return anchor
    }

    private val actionLabelRefresh = ActionLabelRefresh(
        postDelayed = { task, delay -> mainHandler.postDelayed(task, delay); Unit },
        remove = { task -> mainHandler.removeCallbacks(task) },
        isVisible = { labelsVisible },
        refresh = {
            Log.i(TAG, "操作后编号补刷新（1500ms）")
            doShowLabelsNow()
        },
    )

    // 不保存页面内容。普通列表滚动仍在同一页，换窗口或手动点击则废弃旧的补听机会。
    @Volatile private var motionPage = Any()

    // 同一窗口内切换输入焦点也要丢弃云端旧音频。仅主线程递增，录音线程只读，不读取事件文本。
    @Volatile private var labFocusVersion = 0L
    internal val labFocusEpoch: Long get() = labFocusVersion

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED) {
            labFocusVersion++
            if (originalDemoEvents == null) return
        }
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event?.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            event?.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) motionPage = Any()
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event?.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            event?.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) swipeFallback.reset()
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED -> shortcutController.windowEvent(event)
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> shortcutController.panelContentChanged(event)
            AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                shortcutController.nativeEvent(event)
                return
            }
        }
        // 录制器仍需要原生滚动事件，不能被编号的显示状态截断。
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            shortcutController.nativeEvent(event)
        }
        // 跨软件切换检测（v0.57.15）：前台包名变化时追加两次延迟重采——大型 App（抖音）启动时
        // 首个窗口事件在首页加载完成前到达、且内容就位后不发内容变化通知，编号会停留在启动
        // 瞬间的采集（用户实测需滑动一下或隐藏重开才对上；微信等轻量 App 无此现象）。
        // 500ms+1500ms 两段覆盖冷/热启动；doShowLabelsNow 自带 labelsVisible 检查，编号未显示时零动作
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (!pkg.isNullOrEmpty() && pkg != lastEventPackage && pkg != "com.voicecontrol.app") {
                lastEventPackage = pkg
                mainHandler.removeCallbacks(appSwitchRefreshRunnable)
                mainHandler.postDelayed(appSwitchRefreshRunnable, 500L)
                mainHandler.postDelayed(appSwitchRefreshRunnable, 1500L)
                Log.i(TAG, "检测到切换软件 [$pkg]，编号将延迟重采×2")
            }
        }
        // 编号浮层显示时，屏幕内容变化 → 实时刷新编号
        if (!labelsVisible) return
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> scheduleLabelsRefresh()
        }
    }

    /** 跨软件切换后的编号延迟重采（与防抖链独立，见 onAccessibilityEvent 注释） */
    private var lastEventPackage: String? = null
    private val appSwitchRefreshRunnable = Runnable { doShowLabelsNow() }

    override fun onInterrupt() {
        swipeFallback.reset()
        shortcutController.stop()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        RetiredAudioFiles.clean(applicationContext)
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        // 录制列表滚动；收到滚动事件即取消当前手势的补救。
        runCatching {
            serviceInfo = serviceInfo.apply {
                eventTypes = eventTypes or AccessibilityEvent.TYPE_VIEW_SCROLLED or
                    AccessibilityEvent.TYPE_VIEW_FOCUSED
            }
            Log.i(TAG, "已订阅 TYPE_VIEW_SCROLLED")
        }
        createBar()
        swipeFallback.reset()
        // 服务（重）连接时按当前会话状态同步横条：无障碍被系统重启后，
        // 会话还在就恢复显示，会话不在就保持隐藏（绝不凭空挂一条死横条）
        doShowBarOrHide()
        Log.i(TAG, "无障碍服务已连接（会话中=${sessionActive}）")
    }

    /** 按会话状态同步横条可见性（服务连接/重连时调用） */
    private fun doShowBarOrHide() {
        if (sessionActive) {
            doShowBar()
            restoreBar?.run()
        } else doHideBar()
    }

    override fun onDestroy() {
        swipeFallback.reset()
        shortcutController.stop()
        labelsVisible = false
        actionLabelRefresh.cancel()
        removeBar()
        removeLabelsOverlay()
        removeGridOverlay()
        instance = null
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    // ===== 顶部状态横条 =====

    private fun createBar() {
        val wm = windowManager ?: return
        val island = IslandBar(this) {
            if (sessionActive) restoreBar?.run()
        }
        val params = island.windowParams(statusBarHeight())
        // 可见性只跟随会话状态，不跟随无障碍服务：
        // 无障碍服务是常开的（几天不掉线），若默认显示就会变成永久挂在桌面上的死横条
        // ——会话没开始时不可操作、也不会消失（2026-09-08 用户实测发现的 bug）。
        // 用 sessionActive 同时解决启动时序竞态：会话先于服务连接开始时，建条即按会话状态显示。
        island.root.visibility = if (sessionActive) View.VISIBLE else View.GONE
        runCatching { wm.addView(island.root, params) }
        island.attachedParams = params   // 供会话起止挂/摘 KEEP_SCREEN_ON（v0.57.6 常亮方案）
        islandBar = island
    }

    private fun removeBar() {
        islandBar?.let {
            it.dispose()
            runCatching { windowManager?.removeView(it.root) }
        }
        islandBar = null
    }

    /** 获取系统状态栏高度（横条要下移到它下方） */
    private fun statusBarHeight(): Int {
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) resources.getDimensionPixelSize(resId) else 0
    }

    private fun doShowBar() {
        islandBar?.show()
        islandBar?.setKeepScreenOn(true)   // 会话中常亮（v0.57.6）：胶囊可见期间屏幕不灭
    }

    private fun doHideBar() {
        swipeFallback.reset()
        islandBar?.hide()
        islandBar?.setKeepScreenOn(false)  // 会话结束立即摘标志：恢复正常息屏，后台绝无残留
    }

    private fun doUpdateBar(text: String) {
        islandBar?.update(text)
    }

    // ===== 蓝色圆球动画 =====

    /**
     * 滑动时在屏幕中央显示「流光胶囊」：视觉与底层手势 1:1 融合——
     * 光带的起点/终点/时长与 dispatchGesture 的手指路径**完全同源**
     * （同一 SwipeSegment、同一 SWIPE_GESTURE_MS）：同时出发、同时到达、走同一条线。
     * 到达后原地余晖消散 140ms（iOS 式 dissolve），不再边跑边散。
     *
     * 性能：单视图单动画一次绘制（ValueAnimator 只驱动 progress），零每帧分配以外的开销，
     * 与 iOS 系统动画同级，不影响帧率。
     *
     * 注意：本方法可能在识别线程被调用，所有 UI 操作必须 post 到主线程；
     * 结束用「主线程兜底移除」保证视图一定被清掉，不依赖回调。
     */
    /**
     * 启动流光胶囊（必须在主线程调用，且紧跟在 dispatchGesture 之前）。
     *
     * v0.25.2 同步绑定修复：旧实现把动画 post 到主线程队列（晚一拍起跑），
     * 且用减速插值而系统手势是线性播放（中途越走越脱节）——用户实测「动作先出现，光效才出现」。
     * 现改为：同步加视图 + 线性插值，与 dispatchGesture 同一起跑线、同一路径、同一时长——
     * 光头在任一时刻的位置 = 真实手指的位置。余晖段（手势结束后）才允许原地消散。
     */
    private fun startGestureStreak(seg: SwipeSegment, motionMs: Long) {
        val wm = windowManager ?: return
        val streak = GestureStreakView(this, seg, motionMs)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        runCatching { wm.addView(streak, params) }
        Log.i(TAG, "流光启动 dur=${motionMs}ms dist=${seg.dist.toInt()}px")
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = motionMs + AFTERGLOW_MS
            interpolator = LinearInterpolator()   // 与系统手势的线性播放严格一致，中途不脱节
            addUpdateListener { streak.progress = it.animatedValue as Float }
        }
        anim.start()
        // 兜底：无论动画是否正常结束，稍后强制移除，绝不留残影
        mainHandler.postDelayed(
            {
                runCatching { wm.removeView(streak) }
                anim.cancel()
            },
            motionMs + AFTERGLOW_MS + 80L
        )
    }

    /**
     * 流光胶囊 v2：光头沿真实手指路径滑行（同一 SwipeSegment），两节拖尾沿同一条路径回退，
     * 到达终点后原地拉长消散。方向只分横竖两态，几何全部来自 SwipeSegment，无任何独立魔法数。
     */
    private class GestureStreakView(
        context: Context,
        private val seg: SwipeSegment,
        motionMs: Long,
    ) : View(context) {

        var progress = 0f   // 0..1（总时长归一化；≤MOTION_FRACTION 为同步滑行段）
            set(value) { field = value.coerceIn(0f, 1f); invalidate() }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val density = resources.displayMetrics.density
        private val horizontal = seg.startY == seg.endY
        private val len = (seg.dist * 0.42f).coerceIn(density * 64f, density * 150f)
        private val thick = density * 13f
        private val motionFraction = motionMs.toFloat() / (motionMs + AFTERGLOW_MS)

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val motion = (progress / motionFraction).coerceIn(0f, 1f)
            val overall = when {                     // 前 8% 快速渐显，余晖段整体消散
                progress < 0.08f -> progress / 0.08f
                progress > motionFraction -> 1f - (progress - motionFraction) / (1f - motionFraction)
                else -> 1f
            }.coerceIn(0f, 1f)
            if (overall <= 0.01f) return

            val dissolve = ((progress - motionFraction) / (1f - motionFraction))
                .coerceIn(0f, 1f) * 0.18f             // 余晖期轻微拉长=消散感
            val headLen = len * (0.9f + 0.1f * motion + dissolve)

            // 拖尾两节：沿同一条路径向起点方向回退（与真实路径完全重合）
            drawAt(canvas, (motion - 0.16f).coerceIn(0f, 1f), overall * 0.55f, thick * 0.92f, 0x590A84FF, false)
            drawAt(canvas, (motion - 0.32f).coerceIn(0f, 1f), overall * 0.35f, thick * 0.8f, 0x330A84FF, false)
            // 光头：全不透明（用户反馈 v0.20 太淡），头亮尾透
            drawAt(canvas, motion, overall, thick, 0xFF0A84FF, true, headLen)
            // 高光芯
            drawAt(canvas, motion, overall * 0.6f, thick * 0.34f, 0xCCFFFFFF, false, headLen * 0.72f)
        }

        /** 在路径进度 t 处画一枚沿轴胶囊；gradient=true 时头亮尾透（头部=运动方向一侧） */
        private fun drawAt(
            canvas: Canvas, t: Float, alpha: Float, thick: Float,
            color: Long, gradient: Boolean, lenOverride: Float = len,
        ) {
            if (alpha <= 0.01f) return
            val x = seg.startX + (seg.endX - seg.startX) * t
            val y = seg.startY + (seg.endY - seg.startY) * t
            paint.shader = null
            paint.color = color.toInt()
            paint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
            val left: Float; val top: Float; val right: Float; val bottom: Float
            if (horizontal) {
                left = x - lenOverride / 2f; right = x + lenOverride / 2f
                top = y - thick / 2f; bottom = y + thick / 2f
                if (gradient) {
                    val headX = if (seg.endX > seg.startX) right else left
                    val tailX = if (seg.endX > seg.startX) left else right
                    paint.shader = LinearGradient(headX, 0f, tailX, 0f, color.toInt(), Color.TRANSPARENT, Shader.TileMode.CLAMP)
                }
            } else {
                left = x - thick / 2f; right = x + thick / 2f
                top = y - lenOverride / 2f; bottom = y + lenOverride / 2f
                if (gradient) {
                    val headY = if (seg.endY > seg.startY) bottom else top
                    val tailY = if (seg.endY > seg.startY) top else bottom
                    paint.shader = LinearGradient(0f, headY, 0f, tailY, color.toInt(), Color.TRANSPARENT, Shader.TileMode.CLAMP)
                }
            }
            canvas.drawRoundRect(left, top, right, bottom, thick / 2f, thick / 2f, paint)
        }
    }

    // ===== 媒体音量控制（含安全上限）=====

    private fun audioManager(): AudioManager =
        getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /**
     * 增大媒体音量一格，但绝不越过安全上限（[VOLUME_CAP_PERCENT]%）。
     * 到顶时命令仍算「成功执行」（用户意图被尊重，只是安全上不再加大），
     * 并写入 [actionNote] 让横条告知用户为什么不再加。
     */
    private fun volumeUp(): Boolean {
        val am = audioManager()
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val cap = max * VOLUME_CAP_PERCENT / 100
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return if (cur >= cap) {
            actionNote = FeedbackText.VOLUME_PROTECTION
            Log.i(TAG, "VOLUME_UP 到顶：$cur/$max（安全上限 $cap 格）")
            // 已到顶也弹系统面板：让用户亲眼看见滑条顶在上限位置（与手按音量键一致）
            am.setStreamVolume(AudioManager.STREAM_MUSIC, cur, AudioManager.FLAG_SHOW_UI)
            true
        } else {
            val target = minOf(cur + 1, cap)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            actionNote = null
            Log.i(TAG, "VOLUME_UP $cur->$target/$max（安全上限 $cap 格）")
            true
        }
    }

    /** 降低媒体音量一格，最低到 0（等于静音） */
    private fun volumeDown(): Boolean {
        val am = audioManager()
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return if (cur <= 0) {
            actionNote = "音量已达下限"
            Log.i(TAG, "VOLUME_DOWN 到底：0/$max")
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
            true
        } else {
            val target = cur - 1
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            actionNote = null
            Log.i(TAG, "VOLUME_DOWN $cur->$target/$max")
            true
        }
    }

    /** 媒体静音（音量归零；之后说「增加音量」从 0 重新加起，仍受安全上限约束） */
    private fun volumeMute(): Boolean {
        val am = audioManager()
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
        actionNote = null
        Log.i(TAG, "VOLUME_MUTE 静音（原音量档位清零/$max）")
        return true
    }

    // ===== 输入框文本操作探针（开发期诊断，v0.40-Spike，商用前移除）=====
    // 依次验证微信等输入框的可行性并出结论表：
    // 找可编辑节点 → 聚焦 → 读原文 → 设光标到 0 → SET_TEXT 写入 → 回读 → 剪贴板粘贴 → 回读 → 清空恢复。
    // 只在输入框写测试词并清空，绝不发送任何消息。

    private fun findEditableNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        if (root.isEditable) return root
        val all = mutableListOf<AccessibilityNodeInfo>()
        runCatching { collectAllNodes(root, all) }
        var found: AccessibilityNodeInfo? = null
        for (n in all) {
            if (n.isEditable) {
                found = n
                break
            }
        }
        // 未命中的节点也要释放，命中的返回给调用方使用
        all.forEach { if (it !== found) runCatching { it.recycle() } }
        return found
    }

    /** 严格版可编辑检测（v0.57.10 听写触发前置用）：isEditable 且可见且可聚焦。
     *  背景：桌面等页面的隐藏节点（如搜索框）isEditable=true 但不可交互——宽松检测会放行
     *  听写触发、落笔时 SET_TEXT 失败报「未找到输入框」（用户实测吐槽点）。
     *  只做检测不落笔，节点用完即释放 */
    private fun hasVisibleEditable(): Boolean {
        val root = rootInActiveWindow ?: return false
        if (root.isEditable && root.isVisibleToUser && root.isFocusable) return true
        val all = mutableListOf<AccessibilityNodeInfo>()
        runCatching { collectAllNodes(root, all) }
        val hit = all.any { it.isEditable && it.isVisibleToUser && it.isFocusable }
        all.forEach { runCatching { it.recycle() } }
        return hit
    }

    internal data class KeyboardEditor(val window: Int, val info: android.view.inputmethod.EditorInfo)

    private fun keyboardEditor(): KeyboardEditor? {
        if (Build.VERSION.SDK_INT < 33 || !keyboardVisible()) return null
        val root = rootInActiveWindow ?: return null
        val method = inputMethod ?: return null
        val info = method.currentInputEditorInfo ?: return null
        if (!method.currentInputStarted || method.currentInputConnection == null ||
            info.packageName != root.packageName?.toString() || !KeyboardDictation.canWrite(info.inputType)) return null
        return KeyboardEditor(root.windowId, info)
    }

    private fun runTextProbe() {
        val node = findEditableNode()
        if (node == null) {
            Log.w(TAG, "TEXT_PROBE 未找到可编辑节点（是否已聚焦聊天输入框？）")
            return
        }
        Log.i(TAG, "TEXT_PROBE 节点：class=${node.className} editable=${node.isEditable} 原文=[${node.text}]")

        // 1) 聚焦
        val focused = node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        Log.i(TAG, "TEXT_PROBE 聚焦=$focused")

        // 2) 光标：SET_SELECTION 到 0
        val selArgs = android.os.Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 0)
        }
        val sel = node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
        val selPos = runCatching { node.textSelectionStart }.getOrDefault(-1)
        Log.i(TAG, "TEXT_PROBE 设光标 performAction=$sel 实际光标位=$selPos")

        // 3) SET_TEXT 写入
        val setArgs = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "听写测试A")
        }
        val set = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
        val fresh = findEditableNode()
        val afterSet = fresh?.text?.toString() ?: ""
        Log.i(TAG, "TEXT_PROBE SET_TEXT performAction=$set 回读=[$afterSet]")

        // 4) 剪贴板粘贴兜底
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("probe", "粘贴测试B"))
        val fresh2 = findEditableNode()
        val pasted = fresh2?.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        val fresh3 = findEditableNode()
        val afterPaste = fresh3?.text?.toString() ?: ""
        Log.i(TAG, "TEXT_PROBE 粘贴 performAction=$pasted 回读=[$afterPaste]")

        // 5) 光标移到末尾（模拟「移回光标」类操作）
        val endArgs = android.os.Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, afterPaste.length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, afterPaste.length)
        }
        val selEnd = (fresh3 ?: fresh2 ?: node).performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, endArgs)
        Log.i(TAG, "TEXT_PROBE 光标移末尾 performAction=$selEnd")

        // 6) 清空恢复
        val clearArgs = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
        }
        val cleared = (fresh3 ?: fresh2 ?: node).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
        val fresh4 = findEditableNode()
        Log.i(TAG, "TEXT_PROBE 清空 performAction=$cleared 终态=[${fresh4?.text ?: ""}]")
        Log.i(TAG, "TEXT_PROBE 完成")
    }

    // ===== 输入框文本编辑（v0.40.0）=====
    // 实现链已经 TEXT_PROBE 真机实证（微信聊天输入框=标准 EditText，随选朗读共存下树完全可见）：
    // 读文本 → 改写 → ACTION_SET_TEXT 回写 → ACTION_SET_SELECTION 恢复光标。
    // 全部动作失败时写 actionNote（「未找到输入框」等），经 NOTE_ACTIONS 通道告知用户，不静默。

    /** 当前屏幕上的可编辑节点（无则 null） */
    private fun editableNodeOrNull(): AccessibilityNodeInfo? = findEditableNode()

    /** 光标位置：无有效选区信息时视为文本末尾 */
    private fun editCursorOf(n: AccessibilityNodeInfo): Int {
        val len = n.text?.length ?: 0
        val s = runCatching { n.textSelectionStart }.getOrDefault(-1)
        val e = runCatching { n.textSelectionEnd }.getOrDefault(-1)
        return if (s in 0..len && e == s) s else len
    }

    /** 回写文本并把光标放到指定位置（一次 SET_TEXT + 一次 SET_SELECTION） */
    private fun editTextSet(n: AccessibilityNodeInfo, text: CharSequence, cursor: Int): Boolean {
        val setArgs = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
        if (ok) setEditCursor(n, cursor)
        return ok
    }

    private fun setEditCursor(node: AccessibilityNodeInfo, position: Int): Boolean =
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, android.os.Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, position)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, position)
        })

    /** 光标平移（负=左移，正=右移），钳制在 [0, 文本长度] */
    private fun textCursorMove(chars: Int): Boolean {
        val n = editableNodeOrNull()
        if (n == null) { actionNote = "未找到输入框"; return false }
        val len = n.text?.length ?: 0
        val cur = editCursorOf(n)
        val target = (cur + chars).coerceIn(0, len)
        val ok = setEditCursor(n, target)
        actionNote = null
        Log.i(TAG, "TEXT_CURSOR $cur->$target/$len ok=$ok")
        return ok
    }

    private fun cursorFacts(n: AccessibilityNodeInfo) = CursorExecutionGuard.Facts(
        n.isEditable,n.isVisibleToUser,n.isFocused,n.isEnabled,n.text?.length ?: 0,
        n.textSelectionStart,n.textSelectionEnd)

    // 只读当前窗口和输入焦点，不扫描控件树，不尝试聚焦。每句开始及发包前复核。
    internal fun labSpeechAllowed(): Boolean = runCatching {
        if (instance !== this) return false
        val root = (if (Build.VERSION.SDK_INT >= 33) getRootInActiveWindow(0) else rootInActiveWindow)
            ?: return false
        var focus: AccessibilityNodeInfo? = null
        try {
            val owner = root.packageName?.toString() ?: return false
            if (root.windowId < 0 || !root.isVisibleToUser || root.labPrivateField()) return false
            focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focus != null && (focus.windowId != root.windowId || focus.packageName?.toString() != owner ||
                    !focus.isVisibleToUser || !focus.isFocused || focus.labPrivateField())) return false
            // 自绘输入框可能只向输入法暴露密码类型。看不清正在输入哪个框时使用本机。
            if (Build.VERSION.SDK_INT >= 33) {
                val ime = inputMethod?.takeIf { it.currentInputStarted }?.currentInputEditorInfo
                if (ime != null && ime.packageName == owner && ime.inputType != 0 &&
                    (!KeyboardDictation.canWrite(ime.inputType) || LabFocus.sensitiveHint(ime.hintText) ||
                        LabFocus.sensitiveHint(ime.fieldName))) return false
            }
            (focus?.isEditable == true || windows.none { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) &&
                instance === this
        } finally {
            if (focus !== root) focus?.recycle()
            root.recycle()
        }
    }.getOrDefault(false)

    // 小助手只看当前编辑器的属性，不根据所属应用、桌面图标或普通容器拦截。
    internal fun labChatInput(): LabChatInput = runCatching {
        if (instance !== this) return LabChatInput.WINDOW
        val visibleWindows = windows
        val root = rootInActiveWindow ?: visibleWindows.singleOrNull {
            it.isActive && it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        }?.root ?: return LabChatInput.WINDOW
        var focus: AccessibilityNodeInfo? = null
        try {
            val owner = root.packageName?.toString() ?: return LabChatInput.WINDOW
            if (root.windowId < 0 || !root.isVisibleToUser || owner.isBlank()) return LabChatInput.WINDOW
            if (root.privateEditor() || root.isEditable && root.sensitiveLabEditor()) return LabChatInput.PRIVATE
            focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            val editor = focus != null && (focus.isEditable || focus.inputType != 0)
            val sensitive = focus != null && (focus.privateEditor() || editor && focus.sensitiveLabEditor())
            val keyboard = visibleWindows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            val ime = if (Build.VERSION.SDK_INT >= 33) {
                inputMethod?.takeIf { it.currentInputStarted }?.currentInputEditorInfo
                    ?.takeIf { it.packageName == owner || keyboard || editor }
            } else null
            val type = ime?.inputType ?: 0
            val protectedIme = ime != null && (type != 0 || editor || keyboard) &&
                (LabFocus.sensitiveHint(ime.hintText) || LabFocus.sensitiveHint(ime.fieldName))
            val reliable = instance === this && (type == 0 || ime?.packageName == owner) &&
                (!root.isEditable || editor) && (focus == null ||
                    focus.windowId == root.windowId && focus.packageName?.toString() == owner &&
                    (!editor || focus.isFocused && focus.isVisibleToUser))
            LabChatInput.decide(sensitive,editor,keyboard,type,protectedIme,reliable)
        } finally {
            if (focus !== root) focus?.recycle()
            root.recycle()
        }
    }.getOrDefault(LabChatInput.UNAVAILABLE)

    private fun AccessibilityNodeInfo.sensitiveLabEditor(): Boolean {
        if (privateEditor() || Build.VERSION.SDK_INT >= 34 && isAccessibilityDataSensitive) return true
        if (!isEditable && inputType == 0) return false
        return LabFocus.sensitiveHint(viewIdResourceName?.substringAfterLast('/')) ||
            LabFocus.sensitiveHint(contentDescription) ||
            Build.VERSION.SDK_INT >= 26 && LabFocus.sensitiveHint(hintText)
    }

    // 云端收音和写入仍使用原来的额外判断。
    private fun AccessibilityNodeInfo.labPrivateField(): Boolean {
        if (sensitiveLabEditor()) return true
        if (!isEditable && inputType == 0) return false
        val owner = packageName?.toString().orEmpty()
        return owner == this@VoiceControlService.packageName || !LabNavigatorRules.allowedPackage(owner)
    }

    /** 云端听写的焦点只在本机核验，绝不把已有输入内容传给服务商。 */
    internal class LabEditor(private val node: AccessibilityNodeInfo) {
        private val focus = LabFocus(node,node.windowId,node.packageName.toString(),node.editorValue(),
            node.textSelectionStart,node.textSelectionEnd)
        private var closed = false
        @Synchronized fun matches(other: AccessibilityNodeInfo) = !closed &&
            focus.matches(other,other.windowId,other.packageName.toString(),other.editorValue(),
                other.textSelectionStart,other.textSelectionEnd)
        @Synchronized fun close() {
            if (closed) return
            closed = true
            runCatching { node.recycle() }
        }
    }

    private fun labInputNode(): AccessibilityNodeInfo? = runCatching {
        if (instance !== this) return null
        val node = focusedEditableNode() ?: return null
        var keep = false
        try {
            if (node.windowId < 0 || node.labPrivateField()) return null
            val length = node.editorValue().length
            keep = node.textSelectionStart in 0..length &&
                node.textSelectionEnd in node.textSelectionStart..length
            node.takeIf { keep }
        } finally {
            if (!keep) node.recycle()
        }
    }.getOrNull()

    internal fun labEditor(): LabEditor? = labInputNode()?.let(::LabEditor)

    internal fun labStillFocused(editor: LabEditor): Boolean {
        val node = labInputNode() ?: return false
        return try { editor.matches(node) } finally { node.recycle() }
    }

    internal fun labInsert(editor: LabEditor, content: String): Boolean {
        val node = labInputNode() ?: return false
        return try {
            if (!editor.matches(node) || content.isBlank()) return false
            val old = node.editorValue()
            val start = node.textSelectionStart
            editTextSet(node, old.replaceRange(start,node.textSelectionEnd,content), start + content.length)
        } finally { node.recycle() }
    }

    /** 只把用户刚刚指定的动作交给当前密码框。应用不读取剪贴板，不取回填写结果。 */
    internal fun localPasswordAction(action: LabConversation.Password, epoch: Long?): String {
        val changed = "请先选中密码框"
        if (epoch == null || epoch != labFocusEpoch || instance !== this) return changed
        val field = focusedEditableNode() ?: return changed
        return try {
            if (!field.privateEditor() || !field.refresh() || !field.isFocused || !field.isVisibleToUser ||
                !field.isEnabled || !field.privateEditor() || epoch != labFocusEpoch) return changed
            when (action) {
                LabConversation.Password.KEYBOARD -> {
                    field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    "请使用键盘、密码管理器或说「粘贴密码」"
                }
                LabConversation.Password.PASTE ->
                    if (field.performAction(AccessibilityNodeInfo.ACTION_PASTE)) "已请求本机粘贴"
                    else "此密码框不支持粘贴\n请使用键盘输入"
            }
        } finally { field.recycle() }
    }

    private fun focusedEditableNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        var focus: AccessibilityNodeInfo? = null
        try {
            focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focus != null && focus.isEditable && focus.isVisibleToUser && focus.isFocused && focus.isEnabled)
                return focus
        } catch (error: Exception) {
            Log.w(TAG, "输入框焦点不可用", error)
        } finally {
            if (root !== focus) runCatching { root.recycle() }
        }
        runCatching { focus?.recycle() }
        return null
    }

    /** 2026-09-30：新声学动作不能复用“页面第一个输入框”的宽松查找。故障/选区不明即拒绝。 */
    private fun focusedCursorNode(): AccessibilityNodeInfo? {
        val node = focusedEditableNode() ?: return null
        if (runCatching { CursorExecutionGuard.usable(cursorFacts(node)) }.getOrDefault(false)) return node
        runCatching { node.recycle() }
        return null
    }

    /** 按用户可见的字符移动，一次设置光标，避免逐次派发和切开表情。 */
    private fun moveEditableCursor(characters: Int): Boolean {
        actionNote = null
        if (characters == 0 || characters !in -CommandRouting.MAX_CURSOR_STEPS..CommandRouting.MAX_CURSOR_STEPS)
            return false
        val node = focusedEditableNode() ?: run { actionNote = FeedbackText.SELECT_EDITOR; return false }
        return try {
            val text = node.text?.toString().orEmpty()
            val start = node.textSelectionStart
            val end = node.textSelectionEnd
            if (start !in 0..text.length || end !in 0..text.length) {
                actionNote = "无法读取光标位置"
                return false
            }
            val backward = characters < 0
            val cursor = if (backward) minOf(start, end) else maxOf(start, end)
            val boundaries = BreakIterator.getCharacterInstance().apply { setText(text) }
            var target = cursor
            val steps = kotlin.math.abs(characters)
            for (step in 1..steps) {
                val next = if (backward) boundaries.preceding(target) else boundaries.following(target)
                if (next == BreakIterator.DONE) break
                target = next
            }
            if (target == cursor && start == end) {
                actionNote = if (backward) "光标已在开头" else "光标已在末尾"
                return false
            }
            val ok = setEditCursor(node, target)
            actionNote = if (ok) {
                when (target) {
                    0 -> "光标已到开头"
                    text.length -> "光标已到末尾"
                    else -> "光标已${if (backward) "前" else "后"}移 $steps 个字"
                }
            } else "光标无法移动"
            ok
        } catch (error: Exception) {
            Log.w(TAG, "移动光标失败", error)
            actionNote = "光标无法移动"
            false
        } finally {
            runCatching { node.recycle() }
        }
    }

    /** 派发前再次检查同一套焦点条件；不 SET_TEXT、不 ACTION_FOCUS、不重试。 */
    private fun moveFocusedCursor(direction: Int): Boolean {
        val n = focusedCursorNode() ?: run { actionNote=FeedbackText.SELECT_EDITOR; return false }
        return try {
            val f = cursorFacts(n)
            val target = CursorExecutionGuard.next(f,direction) ?: run {
                actionNote="光标无法移动"
                return false
            }
            val args = android.os.Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT,target)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,target)
            }
            val ok = n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION,args)
            actionNote = if (ok) null else "光标移动失败"
            Log.i(TAG,"RECOVERED_CURSOR ${f.start}->$target/${f.length} ok=$ok")
            ok
        } catch (error: Exception) {
            Log.w(TAG,"声音光标执行失败",error)
            actionNote="光标移动失败"
            false
        } finally {
            runCatching { n.recycle() }
        }
    }

    // 不循环模拟退格。第二次读取失焦或文字、选区变化时取消整次修改。
    private fun deleteCharacters(count: Int): Boolean {
        actionNote = null
        val node = focusedCursorNode() ?: run { actionNote = "请先确定光标位置"; return false }
        return try {
            if (node.isPassword || Build.VERSION.SDK_INT >= 26 && node.isShowingHintText) {
                actionNote = "当前输入框不支持删除"
                return false
            }
            val text = node.text?.toString().orEmpty()
            val cursor = node.textSelectionStart
            val start = CursorExecutionGuard.deletionStart(text, cursor, count)
            if (start == null) {
                actionNote = "光标前不足 $count 字"
                return false
            }
            if (!node.refresh() || node.isPassword || !CursorExecutionGuard.usable(cursorFacts(node)) ||
                node.textSelectionStart != cursor || node.text?.toString() != text ||
                Build.VERSION.SDK_INT >= 26 && node.isShowingHintText) {
                actionNote = FeedbackText.EDITOR_CHANGED
                return false
            }
            editTextSet(node, text.removeRange(start, cursor), start).also {
                if (!it) actionNote = "文字删除失败"
            }
        } catch (_: Exception) {
            actionNote = "文字删除失败"
            false
        } finally {
            runCatching { node.recycle() }
        }
    }

    /** 删除光标前一个字符（无光标信息视为末尾）；空文本提示 */
    private fun textDeleteBackward(n: AccessibilityNodeInfo? = editableNodeOrNull()): Boolean {
        if (n == null) { actionNote = "未找到输入框"; return false }
        val text = n.text?.toString() ?: ""
        if (text.isEmpty()) { actionNote = "输入框为空"; return false }
        val cur = editCursorOf(n).coerceIn(0, text.length)
        val delPos = CursorExecutionGuard.previousCharacter(text, cur) ?: run {
            actionNote = "光标已在开头"
            return false
        }
        val newText = text.removeRange(delPos, cur)
        val ok = editTextSet(n, newText, delPos)
        actionNote = null
        Log.i(TAG, "TEXT_DELETE ok=$ok")
        return ok
    }

    /** 清空输入框 */
    private fun textClear(n: AccessibilityNodeInfo? = editableNodeOrNull()): Boolean {
        if (n == null) { actionNote = "未找到输入框"; return false }
        val ok = editTextSet(n, "", 0)
        actionNote = null
        Log.i(TAG, "TEXT_CLEAR ok=$ok")
        return ok
    }

    /** 听写插入：在光标处写入内容，光标移至插入末尾（小米式短听写的落笔动作） */
    private fun textInsert(content: String): Boolean {
        var probe = editableNodeOrNull() ?: run { actionNote = "未找到输入框"; return false }
        // v0.57.17 先聚焦再落笔（抖音搜索页探针实证）：预填推荐词的搜索框在未聚焦态
        // 无光标/选区信息（selectionStart=-1），落笔只能按末尾追加 →「推荐词+新词」；
        // 这类框聚焦瞬间系统触发全选（selectAllOnFocus，键盘打字即整词替换的机制）——
        // 先 ACTION_FOCUS 再重取节点读选区，全选态走替换。微信聊天框光标语义不受影响
        if (!probe.isFocused) {
            runCatching { probe.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            val refocused = editableNodeOrNull()
            if (refocused != null) {
                runCatching { probe.recycle() }
                probe = refocused
            }
        }
        val n = probe
        val text = n.text?.toString() ?: ""
        // 落笔语义三档（v0.57.18 终局，全部实证驱动）：
        // ① 有选区（含全选）→ 替换选中段（键盘语义）
        // ② 无选区但光标有效 → 光标处插入（微信追加/中插）
        // ③ 光标信息完全缺失（selectionStart=-1，抖音搜索框实证：聚焦后仍不报告）→ 整框替换——
        //    该类框多为预填推荐词的搜索框，用户语音输入意图即「搜索这个词」；连 SET_SELECTION
        //    都被拒（探针实证），无任何插入点可用，整框替换是唯一通路
        val s = runCatching { n.textSelectionStart }.getOrDefault(-1)
        val e = runCatching { n.textSelectionEnd }.getOrDefault(-1)
        val head: String
        val tail: String
        when {
            s in 0 until e && e <= text.length -> {
                head = text.substring(0, s); tail = text.substring(e)
                Log.i(TAG, "TEXT_INSERT 选区态 [$s,$e) 替换为 [$content]")
            }
            s >= 0 -> {
                val cur = e.coerceIn(0, text.length)
                head = text.substring(0, cur); tail = text.substring(cur)
            }
            else -> {
                head = ""; tail = ""
                Log.i(TAG, "TEXT_INSERT 无光标态 整框替换为 [$content]（原[${text.length}]字）")
            }
        }
        val newText = head + content + tail
        val ok = editTextSet(n, newText, head.length + content.length)
        actionNote = null
        Log.i(TAG, "TEXT_INSERT [$content] focused=${n.isFocused} ok=$ok")
        return ok
    }

    /** 用同一输入框的快照确定替换位置，再写回这个输入框。 */
    private fun replaceEditableText(find: String, replacement: String, correct: (String) -> String): String? {
        actionNote = null
        val focused = focusedEditableNode()
        val node = focused ?: editableNodeOrNull() ?: run { actionNote = "未找到输入框"; return null }
        return try {
            if (!node.isVisibleToUser || !node.isEnabled || node.isPassword) {
                actionNote = "当前输入框不支持替换"
                return null
            }
            val text = node.text?.toString().orEmpty()
            if (Build.VERSION.SDK_INT >= 26 && node.isShowingHintText) {
                actionNote = FeedbackText.SOURCE_NOT_FOUND
                return null
            }
            val cursor = node.textSelectionEnd.takeIf { focused != null && it in 0..text.length }
            when (val result = TextReplacement.resolve(text, find, replacement, cursor, correct)) {
                is TextReplacement.Result.Change -> {
                    if (!node.refresh() || node.isPassword || !node.isVisibleToUser || !node.isEnabled || !node.isEditable ||
                        (focused != null && !node.isFocused) ||
                        (cursor != null && node.textSelectionEnd != cursor) ||
                        node.text?.toString().orEmpty() != text) {
                        actionNote = FeedbackText.EDITOR_CHANGED
                        return null
                    }
                    val edited = text.replaceRange(result.range, result.replacement)
                    if (editTextSet(node, edited, result.range.first + result.replacement.length)) result.replacement
                    else { actionNote = "文字替换失败"; null }
                }
                TextReplacement.Result.Missing -> { actionNote = FeedbackText.SOURCE_NOT_FOUND; null }
                TextReplacement.Result.Ambiguous -> { actionNote = "找到多处原文\n请将光标移至目标位置"; null }
                TextReplacement.Result.UnclearCharacter -> { actionNote = "请用组词指定要修改的字"; null }
            }
        } catch (error: Exception) {
            Log.w(TAG, "替换文字失败", error)
            actionNote = "文字替换失败"
            null
        } finally {
            runCatching { node.recycle() }
        }
    }

    // ===== 动作执行 =====

    /** 执行动作标识，返回是否成功 */
    private fun performAction(action: String): Boolean =
        actionLabelRefresh.runCommand(action) { performActionNow(action) }

    private fun performActionNow(action: String): Boolean {
        swipeFallback.reset()
        return when (action) {
            "swipe_up" -> scrollSmart(vertical = true, forward = true)
            "swipe_down" -> scrollSmart(vertical = true, forward = false)
            "swipe_left" -> scrollSmart(vertical = false, forward = true)
            "swipe_right" -> scrollSmart(vertical = false, forward = false)
            "nudge_up" -> nudgeCommand(vertical = true, forward = true)
            "nudge_down" -> nudgeCommand(vertical = true, forward = false)
            "nudge_left" -> nudgeCommand(vertical = false, forward = true)
            "nudge_right" -> nudgeCommand(vertical = false, forward = false)
            "zoom_in" -> pinchZoom(zoomIn = true)
            "zoom_out" -> pinchZoom(zoomIn = false)
            "go_back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "go_home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "open_recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "volume_up" -> volumeUp()
            "volume_down" -> volumeDown()
            "volume_mute" -> volumeMute()
            "text_cursor_left" -> textCursorMove(-1)
            "text_cursor_right" -> textCursorMove(1)
            "text_delete" -> textDeleteBackward()
            "text_clear" -> textClear()
            "lock_screen" -> runCatching { performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) }.getOrDefault(false)
            "show_notifications" -> runCatching { performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS) }.getOrDefault(false)
            "show_quick_settings" -> runCatching { performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS) }.getOrDefault(false)
            // 语音截屏（v0.53.0）：走系统全局截屏动作（Android 9+），动画/编辑/保存全由系统接管
            "take_screenshot" -> if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                runCatching { performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT) }.getOrDefault(false)
            } else {
                actionNote = "截屏需安卓 9 以上"
                false
            }
            // 媒体控制（v0.55.0）：走系统媒体会话键（等价耳机线控），任何播放器通用——
            // 不依赖 App 给按钮做无障碍标记（网易云实测按钮标记是「播放暂停」二合一，
            // 说「播放」文字点击会误中「播放模式/播放列表」）
            "play_media" -> {
                val am = getSystemService(android.media.AudioManager::class.java)
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
                true
            }
            "pause_media" -> {
                val am = getSystemService(android.media.AudioManager::class.java)
                if (am.isMusicActive) {
                    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
                    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
                    true
                } else {
                    // 无活动媒体（可能是带「暂停」按钮的非媒体页面）→ 回落文字点击旧通道
                    tapText("暂停")
                }
            }
            "show_labels" -> {
                doHideGrid() // 互斥：编号与网格不可同时显示（2026-09-08 用户实测发现重叠）
                doShowLabels()
                true
            }
            "hide_labels" -> {
                doHideLabels()
                true
            }
            "show_grid" -> doShowGrid()
            "hide_grid" -> {
                doHideGrid()
                true
            }
            "hide_overlays" -> {
                doHideLabels()
                doHideGrid()
                true
            }
            "tap" -> {
                // 网格模式下点击当前网格中心；否则点击屏幕中心
                if (gridPage != null) {
                    tapHitGridCenter = true   // v0.57.21：同步信号，供识别层把「轻点」记成点位动作
                    doTapGridCenter()
                } else {
                    val dm = resources.displayMetrics
                    tapAt(dm.widthPixels / 2f, dm.heightPixels / 2f)
                }
            }
            "double_tap" -> {
                doDoubleTap()
                true
            }
            "long_press" -> {
                doLongPress()
                true
            }
            "grid_back" -> doGridBack()
            else -> {
                Log.w(TAG, "未知动作：$action")
                false
            }
        }
    }

    /** 由方向系数生成滑动段（dx/dy ∈ {-1,0,1}） */
    private fun swipeSegment(dx: Float, dy: Float): SwipeSegment {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val dist = minOf(w, h) * 0.4f
        val cx = w / 2f
        val cy = h / 2f
        return SwipeSegment(cx - dx * dist / 2f, cy - dy * dist / 2f, cx + dx * dist / 2f, cy + dy * dist / 2f)
    }

    /**
     * 平滑拖动（单笔划）：沿滑动段匀速拖动后抬指。
     * 2026-09-09 实证：多段 continueStroke 手势链在真机上被系统静默丢弃（RecyclerView 与
     * WebView 均拖不动），单笔划才是验证过可靠的机制，故废弃多段方案。
     * 丝滑感来自：拖动本身连续无级 + 抬指时的惯性（flick 快扫带惯性滑行，慢拖精准停）。
     */
    private fun smoothDrag(seg: SwipeSegment, durationMs: Long, done: ((Boolean) -> Unit)? = null): Boolean {
        val path = Path().apply {
            moveTo(seg.startX, seg.startY)
            lineTo(seg.endX, seg.endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val callback = done?.let { finish ->
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) = finish(true)
                override fun onCancelled(gestureDescription: GestureDescription) = finish(false)
            }
        }
        val dispatched = dispatchScreenGesture(gesture, callback)
        Log.i(TAG, "平滑拖动 dispatched=$dispatched dur=${durationMs}ms dist=${seg.dist.toInt()}px")
        return dispatched
    }

    /** 摇移的几何：短边 16%、中心对称——慢拖一小段，精准可控，与「滑动」尺度明确区分 */
    private fun nudgeSegment(dx: Float, dy: Float): SwipeSegment {
        val dm = resources.displayMetrics
        val dist = minOf(dm.widthPixels, dm.heightPixels) * 0.16f
        val cx = dm.widthPixels / 2f
        val cy = dm.heightPixels / 2f
        return SwipeSegment(cx - dx * dist / 2f, cy - dy * dist / 2f, cx + dx * dist / 2f, cy + dy * dist / 2f)
    }

    /** 「摇移」= 慢拖精准（与滑动惯性感明确区分）：短边 16%、520ms 慢拖，几乎无惯性，挪多少停多少 */
    private fun nudge(dx: Float, dy: Float): Boolean =
        smoothDrag(nudgeSegment(dx, dy), NUDGE_GESTURE_MS)

    private fun dirOf(vertical: Boolean, forward: Boolean): Pair<Float, Float> =
        if (vertical) (if (forward) 0f to -1f else 0f to 1f)
        else (if (forward) -1f to 0f else 1f to 0f)

    /** 递归遍历无障碍树，收集所有节点（含自身），用于执行滚动与统一释放 */
    private fun collectAllNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int = 0
    ) {
        if (depth > MAX_TREE_DEPTH || out.size >= MAX_TREE_NODES) return
        out.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectAllNodes(child, out, depth + 1)
        }
    }

    private val swipeFallback = SwipeFallback(
        clock = SystemClock::elapsedRealtime,
        post = { task, delay -> mainHandler.postDelayed(task, delay) },
        remove = { task -> mainHandler.removeCallbacks(task) }
    )

    private data class SwipePlan(val segment: SwipeSegment, val target: SwipeFallback.Live?)

    private fun canCheckSwipe(): Boolean = sessionActive && instance === this &&
        !shortcutController.inPrecision && !shortcutController.playing &&
        getSystemService(android.os.PowerManager::class.java)?.isInteractive == true &&
        getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == false

    /** 没有可验证列表的页面（包括短剧）始终只发一次手势。复查时重新定位窗口和列表。 */
    private fun scrollSmart(vertical: Boolean, forward: Boolean): Boolean {
        val (dx, dy) = dirOf(vertical, forward)
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString()
        // 桌面短扫，防止长按进入编辑。最近任务只用手势，不发列表动作。
        if (root == null || pkg == null || pkg == "com.android.systemui" || pkg == "android" || pkg == "com.miui.home") {
            val segment = swipeSegment(dx, dy)
            startGestureStreak(segment, SYSTEM_SWIPE_MS)
            return smoothDrag(segment, SYSTEM_SWIPE_MS)
        }
        val plan = swipePlan(root, pkg, vertical, forward, refresh = false) ?: return false
        val segment = plan.segment
        val recording = shortcutController.recording
        startGestureStreak(segment, SWIPE_GESTURE_MS)
        return swipeFallback.dispatch(plan.target?.position, SWIPE_GESTURE_MS, inspect = {
            runCatching {
                val current = rootInActiveWindow
                if (current == null || current.packageName?.toString() != pkg ||
                    recording != shortcutController.recording) null
                else swipePlan(current, pkg, vertical, forward, refresh = true)
                    ?.takeIf { it.segment == segment }?.target
            }.getOrNull()
        }) { done -> smoothDrag(segment, SWIPE_GESTURE_MS, done) }
    }

    private fun swipePlan(root: AccessibilityNodeInfo, pkg: String, vertical: Boolean, forward: Boolean,
                          refresh: Boolean): SwipePlan? {
        val windows = readInteractiveWindows()
        val active = windows.firstOrNull { it.id == root.windowId }
        val frame = realScreenRect()
        fun RectF.box() = NumberBadgeLayout.Bounds(left, top, right, bottom)
        val (dx, dy) = dirOf(vertical, forward)
        fun path(area: RectF?) = if (area == null) swipeSegment(dx, dy) else
            SwipeSegment.inArea(frame.box(), area.box(), dx, dy,
                android.view.ViewConfiguration.get(this).scaledTouchSlop * 2)
        val behindSideWindow = vertical && active != null && !Rect().also(active::getBoundsInScreen)
            .let { frame.centerX() in it.left.toFloat()..it.right.toFloat() }
        val layers = if (active == null) emptyList() else windows.mapNotNull { candidate ->
            if (candidate.id != active.id) {
                if (candidate.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
                    (candidate.layer <= active.layer && !behindSideWindow) ||
                    candidate.root?.packageName != root.packageName) return@mapNotNull null
            }
            val rect = RectF(Rect().also(candidate::getBoundsInScreen))
            if (!rect.intersect(frame)) return@mapNotNull null
            ScrollPanel.Window(candidate.id, candidate.layer, candidate.isFocused, rect.box())
        }
        val selected = ScrollPanel.swipeWindow(root.windowId, layers, vertical, frame.box())
        val keyboards = if (!vertical) emptyList() else windows.mapNotNull { candidate ->
            if (candidate.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                selected != null && candidate.layer <= selected.layer) return@mapNotNull null
            RectF(Rect().also(candidate::getBoundsInScreen)).box()
        }
        if (vertical && selected == null && layers.any { it.id == root.windowId }) {
            // 只有边缘细条可读。仍向可见屏幕中间发一次手势，不猜测背景列表。
            val middle = RectF(frame)
            middle.bottom = ScrollPanel.visibleBottom(frame.box(), keyboards)
            return SwipePlan(path(middle) ?: return null, null)
        }
        val window = if (selected == null) active else windows.first { it.id == selected.id }
        val scope = if (window == null || window.id == root.windowId) root else window.root ?: return null
        if (scope.packageName != root.packageName) return null
        val viewport = if (window == null) RectF(frame) else selected?.bounds?.let {
            RectF(it.left, it.top, it.right, it.bottom)
        } ?: return null
        val bottom = ScrollPanel.visibleBottom(viewport.box(), keyboards)
        val keyboardCutsPage = bottom < viewport.bottom || keyboards.any {
            it.top == bottom && viewport.centerX() in it.left..it.right
        }
        viewport.bottom = bottom
        if (viewport.height() <= 0f) return null
        val surface = SwipeSurface.scan(scope, viewport.box(), MAX_POPUP_TREE_VISITS, vertical, keyboardCutsPage)
        val front = window != null && active != null && window.layer > active.layer
        val area = surface.panel?.let { panel ->
            val lane = if (selected != null && vertical) ScrollPanel.uncoveredLane(panel, selected, layers) else null
            RectF(lane?.left ?: panel.left, panel.top, lane?.right ?: panel.right, panel.bottom)
        } ?: viewport.takeIf { vertical || front || it.width() < frame.width() * .95f || it.height() < frame.height() * .85f }
        val segment = path(area) ?: return null
        if (window == null || window.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
            window.id != scope.windowId || !canCheckSwipe() ||
            windows.any { it.layer > window.layer && it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                Rect().also(it::getBoundsInScreen).contains(((segment.startX + segment.endX) / 2).toInt(),
                    ((segment.startY + segment.endY) / 2).toInt()) })
            return SwipePlan(segment, null)

        val request = SwipeFallback.Request(pkg, scope.windowId, vertical, forward)
        val live = runCatching {
            surface.inspect(request, root.windowId, frame.box(), viewport.box(), refresh) { node, action ->
                val sent = canCheckSwipe() && runCatching { node.performAction(action) }.getOrDefault(false)
                Log.i(TAG, "滑动复查：同一前景列表未移动，定向滚动派发=$sent")
                actionLabelRefresh.onDispatched(sent)
            }
        }.getOrNull()
        return SwipePlan(segment, live?.takeIf { segment.inside(it.position.listBox) })
    }

    /** 摇移只移动页面；2026-10-15 用户要求取消顶部胶囊随方向弹动。 */
    private fun nudgeCommand(vertical: Boolean, forward: Boolean): Boolean {
        val pkg = rootInActiveWindow?.packageName?.toString()
        if (pkg == null || pkg == "com.android.systemui" || pkg == "android" || pkg == "com.miui.home") {
            actionNote = "当前页面不支持摇移"
            return false
        }
        val (dx, dy) = dirOf(vertical, forward)
        return nudge(dx, dy)
    }

    /**
     * 双指捏合缩放（v0.34.0，看图片/网页）：两只手指水平对称布局，屏幕中心为轴
     * 同时向外张开（放大）或向内合拢（缩小），500ms 匀速——系统按标准双指捏合处理。
     * 桌面/系统页拒绝（双指捏合会触发桌面编辑态，安全第一，横条提示），与摇移同一保护。
     */
    private fun pinchZoom(zoomIn: Boolean): Boolean {
        val pkg = rootInActiveWindow?.packageName?.toString()
        if (pkg == null || pkg == "com.android.systemui" || pkg == "android" || pkg == "com.miui.home") {
            actionNote = "当前页面不支持缩放"
            return false
        }
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val cy = dm.heightPixels / 2f
        // 手指横向对称：起点半距 → 终点半距（放大=张开，缩小=合拢）
        val halfStart = dm.widthPixels * (if (zoomIn) 0.13f else 0.32f)
        val halfEnd = dm.widthPixels * (if (zoomIn) 0.32f else 0.13f)
        val pathL = android.graphics.Path().apply {
            moveTo(cx - halfStart, cy); lineTo(cx - halfEnd, cy)
        }
        val pathR = android.graphics.Path().apply {
            moveTo(cx + halfStart, cy); lineTo(cx + halfEnd, cy)
        }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(pathL, 0, PINCH_GESTURE_MS))
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(pathR, 0, PINCH_GESTURE_MS))
            .build()
        val dispatched = dispatchScreenGesture(gesture)
        Log.i(TAG, "双指${if (zoomIn) "放大" else "缩小"} dispatched=$dispatched")
        return dispatched
    }

    /** 只在手势派发后安排一次补读；绝不重放手势，既有快速刷新不变。 */
    private fun dispatchScreenGesture(gesture: GestureDescription, callback: GestureResultCallback? = null): Boolean {
        if (callback == null) swipeFallback.reset()
        return actionLabelRefresh.onDispatched(shortcutController.dispatchSpoken(gesture, callback))
    }

    /** 在指定屏幕坐标模拟一次真实点击（对桌面小组件等 performAction 无效的元素同样生效） */
    private fun tapAt(x: Float, y: Float): Boolean {
        // 2026-09-14 裘晨阳三次崩溃实证：负坐标（目标在屏幕外，如桌面旁页/负一屏）会让
        // StrokeDescription 直接 FATAL 炸进程、语音会话陪葬——先 clamp 屏幕内，再兜 runCatching。
        // 参考系=realScreenRect：displayMetrics 偏小，会把底栏点击硬拉上去点错位置
        val sb = realScreenRect()
        val cx = x.coerceIn(0f, sb.right)
        val cy = y.coerceIn(0f, sb.bottom)
        val path = Path().apply {
            moveTo(cx, cy)
            lineTo(cx, cy)
        }
        return runCatching {
            val stroke = GestureDescription.StrokeDescription(path, 0, TAP_DURATION_MS)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchScreenGesture(gesture)
        }.getOrDefault(false)
    }

    /** 原地长按：同一点、时长拉长，系统识别为长按（如桌面图标长按出菜单） */
    private fun longPressAt(x: Float, y: Float): Boolean {
        // 同 tapAt：负坐标必炸进程，clamp + runCatching 双保险（参考系=realScreenRect）
        val sb = realScreenRect()
        val cx = x.coerceIn(0f, sb.right)
        val cy = y.coerceIn(0f, sb.bottom)
        val path = Path().apply {
            moveTo(cx, cy)
            lineTo(cx, cy)
        }
        return runCatching {
            val stroke = GestureDescription.StrokeDescription(path, 0, LONG_PRESS_DURATION_MS)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchScreenGesture(gesture)
        }.getOrDefault(false)
    }

    /** 当前「点击目标」坐标：网格模式=网格中心，否则屏幕中心；网格浮层未就绪返回 null */
    private fun currentTapPoint(): Pair<Float, Float>? {
        if (gridPage != null) return gridPoint(null)
        val dm = resources.displayMetrics
        return (dm.widthPixels / 2f) to (dm.heightPixels / 2f)
    }

    /** 双击：与「轻点」同位置，连续点两次 */
    private fun doDoubleTap() {
        val (x, y) = currentTapPoint() ?: return
        tapAt(x, y)
        mainHandler.postDelayed({ tapAt(x, y) }, DOUBLE_TAP_GAP_MS)
    }

    /** 长按：与「轻点」同位置，按住不动约 0.65 秒 */
    private fun doLongPress() {
        val (x, y) = currentTapPoint() ?: return
        longPressAt(x, y)
    }

    // ===== 编号网格（第①步：元素编号） =====

    private class LabelScanLimit(private var remaining: Int) {
        var exhausted = false
            private set

        fun takeChild(): Boolean {
            if (remaining == 0) {
                exhausted = true
                return false
            }
            remaining--
            return true
        }
    }

    /** 遍历无障碍树，收集可点击元素的节点（保留引用以便后续点击） */
    private fun collectClickable(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int = 0,
        limit: LabelScanLimit? = null,
    ) {
        // 与 collectAllNodes 同款防御上限：遇巨型页面（几千节点）绝不无限递归，避免主线程卡死 ANR
        if (depth > MAX_TREE_DEPTH || out.size >= MAX_TREE_NODES) return
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (node.isVisibleToUser && !rect.isEmpty && SliderNode.isControl(node)) {
            // 2026-12-13：HyperOS 两个 slider 都为 clickable=false。相同边界的容器只占一个号。
            val parent = out.indexOfLast { Rect().also(it::getBoundsInScreen) == rect }
            if (parent < 0) out.add(node) else out[parent] = node
        } else if (node.isClickable && rect.width() >= dp(24) && rect.height() >= dp(24)) {
            out.add(node)
        }
        for (i in 0 until node.childCount) {
            if (limit?.takeChild() == false) break
            val child = node.getChild(i) ?: continue
            collectClickable(child, out, depth + 1, limit)
        }
    }

    /**
     * 编号收集（v0.37.0，对标苹果 Show numbers）：可点击节点 + 带文字的叶子节点。
     *
     * 背景（2026-09-11 用户报障：微信聊天页不显示编号）：微信聊天消息气泡在无障碍树里
     * 不标记 isClickable，纯 clickable 收集在聊天页结果为空。苹果的做法是给所有可见元素编号，
     * 点击走坐标手势——不依赖节点是否声明可点击。
     *
     * 规则：可点击节点优先；补充「有文字/内容描述且无子节点」的叶子节点，
     * 已被可点击节点边界包含的不重复编（列表行内的文字不另占号，原页面编号不漂移）；
     * 同边界去重（微信常把同一段文字暴露在父子两层）。
     */
    private fun collectLabelNodes(
        root: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        popup: Boolean = false,
    ): Boolean {
        val clickable = mutableListOf<AccessibilityNodeInfo>()
        val texts = mutableListOf<AccessibilityNodeInfo>()
        val clickableLimit = if (popup) LabelScanLimit(MAX_POPUP_TREE_VISITS) else null
        val textLimit = if (popup) LabelScanLimit(MAX_POPUP_TREE_VISITS) else null
        val readClickables = runCatching { collectClickable(root, clickable, limit = clickableLimit) }
        val readTexts = runCatching { collectTextLeaf(root, texts, limit = textLimit) }
        val screen = realScreenRect()
        fun hasScrollableAncestor(node: AccessibilityNodeInfo): Boolean {
            var parent = node.parent
            var depth = 0
            while (parent != null && depth++ < MAX_TREE_DEPTH) {
                if (parent.isScrollable) return true
                parent = parent.parent
            }
            return false
        }
        fun isInsideCollapsibleAppBar(node: AccessibilityNodeInfo): Boolean {
            var parent = node.parent
            var depth = 0
            while (parent != null && depth++ < MAX_TREE_DEPTH) {
                val id = parent.viewIdResourceName?.lowercase().orEmpty()
                val type = parent.className?.toString()?.lowercase().orEmpty()
                if (id.contains("appbar") || id.contains("app_bar") ||
                    type.contains("appbarlayout")) return true
                parent = parent.parent
            }
            return false
        }
        // 顶部固定按钮/标签的下边界，是被折叠滚动内容的遮挡线。知乎等页面在头部
        // 完全缩起后仍给旧节点返回 visible=true 和屏内 bounds，单凭 visible/中心无法排除。
        val topBarBottom = clickable.asSequence().filter { !hasScrollableAncestor(it) }
            .map { c -> val r = Rect(); c.getBoundsInScreen(r); c to r }
            .filter { (c, r) ->
                c.isVisibleToUser && r.top >= 0 && r.top < screen.bottom * 0.12f &&
                    r.bottom <= screen.bottom * 0.18f && r.height() <= screen.bottom * 0.1f &&
                    r.width() <= screen.right * 0.45f
            }.maxOfOrNull { it.second.bottom.toFloat() } ?: 0f
        fun onScreen(node: AccessibilityNodeInfo, rect: Rect): Boolean =
            NumberBadgeLayout.isTargetOnScreen(
                NumberBadgeLayout.Bounds(rect.left.toFloat(), rect.top.toFloat(),
                    rect.right.toFloat(), rect.bottom.toFloat()), screen.right, screen.bottom) &&
                !NumberBadgeLayout.isHiddenBehindTopBar(
                    NumberBadgeLayout.Bounds(rect.left.toFloat(), rect.top.toFloat(),
                        rect.right.toFloat(), rect.bottom.toFloat()),
                    topBarBottom, hasScrollableAncestor(node) && isInsideCollapsibleAppBar(node))
        // 有些 App 滚动后仍把离屏节点留在无障碍树里；不能让它们占编号或挤到顶边。
        clickable.removeAll { c ->
            val r = Rect(); c.getBoundsInScreen(r)
            !onScreen(c, r)
        }
        val clickRects = clickable.map { c ->
            val r = Rect(); c.getBoundsInScreen(r); r
        }
        val seen = mutableSetOf<String>()
        texts.forEach { t ->
            val r = Rect(); t.getBoundsInScreen(r)
            if (!onScreen(t, r)) return@forEach
            if (r.width() < dp(24) || r.height() < dp(24)) return@forEach
            if (clickRects.any { it.contains(r) }) return@forEach
            val key = "${r.left},${r.top},${r.right},${r.bottom}"
            if (!seen.add(key)) return@forEach
            clickable.add(t)
        }
        out.addAll(clickable)
        return readClickables.isSuccess && readTexts.isSuccess &&
            clickableLimit?.exhausted != true && textLimit?.exhausted != true
    }

    /** 收集带文字/内容描述的叶子节点（无子节点层） */
    private fun collectTextLeaf(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int = 0,
        limit: LabelScanLimit? = null,
    ) {
        if (depth > MAX_TREE_DEPTH || out.size >= MAX_TREE_NODES) return
        val hasText = !node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank()
        if (hasText && node.childCount == 0) {
            out.add(node)
        }
        for (i in 0 until node.childCount) {
            if (limit?.takeChild() == false) break
            val child = node.getChild(i) ?: continue
            collectTextLeaf(child, out, depth + 1, limit)
        }
    }

    private data class LabelPopup(
        val windowInfo: AccessibilityWindowInfo,
        val geometry: NumberPopupWindows.Window,
    )
    private data class LabelTarget(val rect: Rect, val popup: NumberPopupWindows.Window?)
    private data class LabelCandidate(val node: AccessibilityNodeInfo, val target: LabelTarget)

    internal fun readInteractiveWindows(): List<AccessibilityWindowInfo> =
        runCatching { windows }.getOrDefault(emptyList())

    private val labelPanels by lazy { SystemPanelWindows(this) }

    private fun labelRoot(interactiveWindows: List<AccessibilityWindowInfo>): AccessibilityNodeInfo? {
        val active = rootInActiveWindow ?: runCatching {
            interactiveWindows.firstOrNull { it.isFocused }?.root ?: interactiveWindows.firstOrNull()?.root
        }.getOrNull() ?: return null
        if (SystemPanelLayout.systemOwner(active.packageName?.toString())) return active
        return runCatching { labelPanels.controlsAbove(interactiveWindows, active.windowId) }.getOrNull() ?: active
    }

    // 2026-11-24 朋友圈实测：赞/评论在非焦点的应用子窗口，活动根仍是朋友圈。
    private fun labelPopups(activeId: Int, interactiveWindows: List<AccessibilityWindowInfo>): List<LabelPopup> {
        val active = interactiveWindows.firstOrNull {
            it.id == activeId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        } ?: return emptyList()
        if (active.childCount == 0) return emptyList()

        val applicationWindows = interactiveWindows.filter {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.layer >= active.layer
        }.associateBy { it.id }
        val geometry = applicationWindows.values.map { window ->
            val rect = Rect().also(window::getBoundsInScreen)
            val parentId = if (window.id == activeId) null else runCatching { window.parent?.id }.getOrNull()
            NumberPopupWindows.Window(
                window.id, parentId, window.layer,
                NumberBadgeLayout.Bounds(rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat()),
            )
        }
        return NumberPopupWindows.above(activeId, geometry).map { popup ->
            LabelPopup(applicationWindows.getValue(popup.id), popup)
        }
    }

    private fun popupRoot(popup: LabelPopup, owner: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        runCatching { popup.windowInfo.root }.getOrNull()?.takeIf { it.packageName == owner.packageName }

    private fun screenLabelCandidates(root: AccessibilityNodeInfo, popups: List<LabelPopup>): List<LabelCandidate> {
        val bounds = popups.map { it.geometry }
        val candidates = mutableListOf<LabelCandidate>()
        fun collect(windowRoot: AccessibilityNodeInfo, popup: NumberPopupWindows.Window?) {
            val nodes = mutableListOf<AccessibilityNodeInfo>()
            runCatching { collectLabelNodes(windowRoot, nodes, popup = popup != null) }
            for (node in nodes) {
                if (popup != null && !node.isVisibleToUser) continue
                val rect = Rect().also(node::getBoundsInScreen)
                if (NumberPopupWindows.acceptsPoint(bounds, popup, rect.exactCenterX(), rect.exactCenterY())) {
                    candidates.add(LabelCandidate(node, LabelTarget(rect, popup)))
                }
            }
        }
        collect(root, null)
        for (popup in popups.take(MAX_NUMBER_POPUPS)) {
            popupRoot(popup, root)?.let { collect(it, popup.geometry) }
        }
        candidates.sortWith(compareBy({ it.target.rect.top }, { it.target.rect.left }))
        return candidates
    }

    /** 显示编号网格：遍历当前窗口可点击元素，叠加数字标签 + 网格线（不拦截触摸） */
    private fun doShowLabels() {
        labelsVisible = true
        labelRetryCount = 0
        lastLabelSig = null
        mainHandler.post { doShowLabelsNow() }
    }
    /** 实际遍历并绘制编号（供首次显示与实时刷新共用） */
    private fun doShowLabelsNow() {
        if (!labelsVisible) {
            Log.w(TAG, "doShowLabelsNow：labelsVisible=false，跳过绘制")
            return
        }
        val interactiveWindows = readInteractiveWindows()
        val root = labelRoot(interactiveWindows) ?: run {
            Log.w(TAG, "显示编号失败：拿不到当前窗口，稍后重试")
            retryLabels()
            return
        }
        val popups = labelPopups(root.windowId, interactiveWindows)
        val candidates = screenLabelCandidates(root, popups)
        if (candidates.isEmpty()) {
            // 关键：空结果绝不保留旧编号——残留的错位编号比没有编号更误导。
            // 页面过渡期树未就绪时限次重试；重试仍为空（真·无可编号页面）就摘掉覆盖层。
            Log.w(TAG, "显示编号：当前页面没有可编号元素，移除旧编号并重试")
            removeLabelsOverlay()
            retryLabels()
            return
        }
        val targets = candidates.map { it.target }
        val rects = targets.map { it.rect }
        val sliders = mutableSetOf<Int>()
        val keys = candidates.mapIndexed { i, candidate ->
            if (SliderNode.isControl(candidate.node)) sliders.add(i + 1)
            candidate.key()
        }
        val reviewSnapshot = NumberReviewContext.Snapshot(root.windowId,
            root.packageName?.toString().orEmpty(), keys, sliders)
        labelRetryCount = 0
        // 指纹与上次相同（页面稳定）→ 不重画；不同（切页/滚动）→ 重画并安排一次落定复查
        val sig = rects.joinToString(",") { "${it.left},${it.top},${it.right},${it.bottom}" }
        if (sig != lastLabelSig) {
            lastLabelSig = sig
            // 注意：removeLabelsOverlay 会清空快照，labelTargets 必须在重画之后回填——
            // 首版写在前面，抖音信息流持续翻腾→持续重画→快照刚存就被清，7 分钟后点击仍失败（真机实锤）
            removeLabelsOverlay()
            val view = LabelsOverlayView(this, rects)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            runCatching { windowManager?.addView(view, params) }
            labelsOverlayView = view
            Log.i(TAG, "编号网格已显示：${rects.size} 个元素，${popups.size} 个应用子窗口")
            mainHandler.removeCallbacks(settleLabelsRunnable)
            mainHandler.postDelayed(settleLabelsRunnable, 600)
        }
        // 快照与屏幕所画严格一致：重画分支或稳定分支都在此回填（落定复查会再刷新）
        labelTargets = targets
        numberSnapshot = reviewSnapshot
    }

    private fun LabelCandidate.key(): String {
        val r = target.rect
        // 2026-12-21：调一格会把「亮度 52%」改成「亮度 50%」。不可因此失去原滑块，
        // 也不能只凭相同 viewId 重复调节系统中另一根同名滑块。
        if (SliderNode.isControl(node)) return listOf(node.windowId, node.viewIdResourceName,
            node.className, node.hashCode(), SliderControl.stableLabel(node.text),
            SliderControl.stableLabel(node.contentDescription), "${r.left},${r.top},${r.right},${r.bottom}").joinToString("\u001f")
        return listOf(node.windowId, node.viewIdResourceName, node.className, node.text, node.contentDescription,
            "${r.left},${r.top},${r.right},${r.bottom}").joinToString("\u001f")
    }

    private fun doAdjustSlider(plan: CommandRouting.Decision.AdjustSlider, heard: NumberReviewContext.Snapshot?,
                               permit: (Boolean) -> Boolean): SliderResult {
        if (!labelsVisible || labelsOverlayView?.isAttachedToWindow != true || heard == null) return SliderResult.HIDDEN
        val index = plan.number - 1
        val snapshot = numberSnapshot ?: return SliderResult.HIDDEN
        val target = labelTargets.getOrNull(index) ?: return SliderResult.MISSING
        fun changed(): SliderResult {
            scheduleLabelsRefresh()
            return SliderResult.CHANGED
        }
        if (plan.number !in snapshot.sliderNumbers) return SliderResult.NOT_SLIDER
        if (plan.number !in heard.sliderNumbers) return changed()
        val windows = readInteractiveWindows()
        val root = labelRoot(windows) ?: return changed()
        if (root.windowId != snapshot.windowId || root.packageName?.toString() != snapshot.packageName) return changed()
        // 同名、同 ID 的两根滑块必须靠当前编号的窗口和位置区分。页面换了不改猜别的滑块。
        val live = screenLabelCandidates(root, labelPopups(root.windowId, windows)).getOrNull(index) ?: return changed()
        val node = live.node
        if (target != live.target || !node.refresh() || Rect().also(node::getBoundsInScreen) != target.rect ||
            !SliderControl.sameTarget(heard, snapshot, index, live.key()) ||
            !shortcutPointExposed(node.windowId, target.rect.centerX(), target.rect.centerY())) return changed()
        val result = SliderNode.adjust(node, plan.increase, snapshot.packageName,
            { audioManager().getStreamMaxVolume(AudioManager.STREAM_MUSIC) }, permit)
        if (result.sent) {
            scheduleLabelsRefresh()
            actionLabelRefresh.onDispatched(true)
        }
        return result
    }

    /** 落定复查：600ms 后再刷新一次，纠正切换过渡期可能画错的位置 */
    private val settleLabelsRunnable = Runnable { doShowLabelsNow() }

    private fun doHideLabels() {
        labelsVisible = false
        actionLabelRefresh.cancel()
        labelRetryCount = 0
        lastLabelSig = null
        mainHandler.removeCallbacks(refreshLabelsRunnable)
        mainHandler.removeCallbacks(settleLabelsRunnable)
        mainHandler.post { removeLabelsOverlay() }
    }

    /** 取第 number 个可编号元素的中心坐标。优先按「显示编号」快照（屏幕画着几号就点几号）；
     *  无快照（编号未显示时的兜底）按原逻辑现遍历。越界/屏幕外返回 null */
    private fun labelCenter(
        root: AccessibilityNodeInfo,
        interactiveWindows: List<AccessibilityWindowInfo>,
        number: Int,
    ): Pair<Float, Float>? {
        if (number < 1) return null
        val popups = labelPopups(root.windowId, interactiveWindows)
        val snap = labelTargets
        if (snap.isNotEmpty()) {
            val target = snap.getOrNull(number - 1)
            if (target == null) {
                Log.w(TAG, "定位失败：编号 $number 超出快照范围（快照共 ${snap.size} 个）")
                return null
            }
            val rect = target.rect
            if (numberSnapshot?.windowId != root.windowId || !NumberPopupWindows.acceptsPoint(
                    popups.map { it.geometry }, target.popup, rect.exactCenterX(), rect.exactCenterY(),
                )) {
                Log.w(TAG, "定位失败：编号 $number 的窗口已关闭、移动或被覆盖")
                if (labelsVisible) scheduleLabelsRefresh()
                return null
            }
            return onScreenCenter(rect, number)
        }
        val candidates = screenLabelCandidates(root, popups)
        if (number > candidates.size) {
            Log.w(TAG, "定位失败：编号 $number 超出范围（共 ${candidates.size} 个）")
            return null
        }
        return onScreenCenter(candidates[number - 1].target.rect, number)
    }

    /** 真实屏幕边界（含手势条区域）。2026-09-14 抖音真机实锤：服务上下文的
     *  resources.displayMetrics 比物理屏矮一截，edge-to-edge 底栏元素（bounds 铺到 2756）
     *  的中心被误判「屏幕外」→ 用户报「点不到最底下编号」。API 30+ 用 maximumWindowMetrics，
     *  更早回退 Display.getRealMetrics（同为物理尺寸），失败才退 displayMetrics */
    private fun realScreenRect(): RectF {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val b = runCatching {
                (getSystemService(WindowManager::class.java) as? WindowManager)
                    ?.maximumWindowMetrics?.bounds
            }.getOrNull()
            if (b != null) return RectF(0f, 0f, b.width().toFloat(), b.height().toFloat())
        }
        return runCatching {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY)?.getRealMetrics(dm)
            RectF(0f, 0f, dm.widthPixels.toFloat(), dm.heightPixels.toFloat())
        }.getOrDefault(RectF(0f, 0f, resources.displayMetrics.widthPixels.toFloat(), resources.displayMetrics.heightPixels.toFloat()))
    }

    /** 中心点必须在真实屏幕内（防旁页/负一屏负坐标炸手势，2026-09-14 崩溃修复的体检保留）；
     *  参考系=realScreenRect（displayMetrics 偏小会误杀底栏元素）。不在返回 null */
    private fun onScreenCenter(rect: Rect, number: Int): Pair<Float, Float>? {
        val cx = rect.exactCenterX()
        val cy = rect.exactCenterY()
        val sb = realScreenRect()
        if (cx < 0f || cy < 0f || cx > sb.right || cy > sb.bottom) {
            Log.w(TAG, "定位失败：编号 $number 在屏幕外（bounds=$rect）")
            return null
        }
        return cx to cy
    }

    /** 点击第 number 个可点击元素（优先按「显示编号」快照定位：所见即所点） */
    private fun doTapLabel(number: Int): Boolean {
        if (number < 1) return false
        // 主线程（识别回调本就在主线程）直接执行并如实返回——旧版派发即返回 true，
        // 抖音现场实锤：使用记录出现「没点上却记 已执行」的假成功
        if (android.os.Looper.myLooper() == mainLooper) return tapLabelInternal(number)
        mainHandler.post { tapLabelInternal(number) }
        return true   // 非主线程兜底：无法同步取结果（正常调用都走主线程分支）
    }

    private fun tapLabelInternal(number: Int): Boolean {
        val interactiveWindows = readInteractiveWindows()
        val root = labelRoot(interactiveWindows)
        if (root == null) {
            warnBar("无法读取当前页面")
            Log.w(TAG, "点击编号 $number 失败：拿不到当前窗口")
            return false
        }
        val c = labelCenter(root, interactiveWindows, number)
        if (c == null) {
            // 假成功是欺骗：编号越界必须明确告知，而不是闪一下「已执行」
            warnBar("未找到编号 $number")
            Log.w(TAG, "点击编号 $number 失败：越界/无窗口")
            return false
        }
        val recorded = if (shortcutController.acceptsVoiceSteps) shortcutController.describePoint(c.first.toInt(), c.second.toInt()) else null
        val ok = tapWithVerify(c.first, c.second, "编号 $number")
        if (ok && recorded != null) shortcutController.numberTapped(recorded, c.first.toInt(), c.second.toInt())
        Log.i(TAG, "点击编号 $number @(${c.first.toInt()},${c.second.toInt()}) -> $ok")
        return ok
    }

    /** 长按第 number 个可编号元素（编号模式：显示编号后说「长按 1」）。
     *  2026-09-30 执行反馈分层轮：旧实现无条件 post 后返回 true——编号越界/无窗口也要等
     *  排队跑完才弹「没有编号」，而 VoiceService 已先写了「已执行」（已排队被谎报成已执行）。
     *  修法=doTapLabel 同款主线程同步：越界/无窗口同步返回 false，反馈符合真实证据。 */
    private fun doLongPressLabel(number: Int): Boolean {
        if (number < 1) return false
        if (android.os.Looper.myLooper() == mainLooper) return longPressLabelInternal(number)
        mainHandler.post { longPressLabelInternal(number) }
        return true   // 非主线程兜底：无法同步取结果（正常调用都走主线程分支）
    }

    private fun longPressLabelInternal(number: Int): Boolean {
        val interactiveWindows = readInteractiveWindows()
        val root = labelRoot(interactiveWindows)
        if (root == null) {
            warnBar("无法读取当前页面")
            Log.w(TAG, "长按编号 $number 失败：拿不到当前窗口")
            return false
        }
        val c = labelCenter(root, interactiveWindows, number)
        if (c == null) {
            warnBar("未找到编号 $number")
            Log.w(TAG, "长按编号 $number 失败：越界/无窗口")
            return false
        }
        lastLongPressPoint = c   // 目标确定即登记（供「重复」回放同一点位，2026-09-30）
        val ok = longPressAt(c.first, c.second)
        Log.i(TAG, "长按编号 $number @(${c.first.toInt()},${c.second.toInt()}) -> $ok")
        return ok
    }

    /** 长按屏幕正中间（长按待命模式下说「中间」时调用）。
     *  2026-09-30：落点登记（供「重复」回放同一点位）。 */
    private fun doLongPressCenter(): Boolean {
        val dm = resources.displayMetrics
        val c = dm.widthPixels / 2f to dm.heightPixels / 2f
        lastLongPressPoint = c
        return longPressAt(c.first, c.second)
    }

    // ===== 点击闭环校验（A 线）=====
    // 同滚动假成功同源：节点 CLICK 动作返回 true ≠ 界面真有反应。点击后复抓窗口结构指纹，
    // 没变则补发一次真实坐标手势点击（模拟真手指，走完整触摸链）。
    // 指纹 = 窗口内所有可见节点的「类名短名+包名+bounds」抽样拼接（截前 64 个节点，够区分页面态）。

    /** 窗口结构指纹（用于点击效果校验；与滚动指纹不同，这个看全窗口） */
    private fun windowFingerprint(): String? {
        val root = rootInActiveWindow ?: return null
        val all = mutableListOf<AccessibilityNodeInfo>()
        runCatching { collectAllNodes(root, all) }
        val sb = StringBuilder()
        try {
            var count = 0
            for (n in all) {
                if (count >= 64) break
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.isEmpty) continue
                val cls = (n.className?.toString() ?: "").substringAfterLast('.')
                sb.append(cls).append('@').append(r.toString()).append(';')
                count++
            }
        } finally {
            all.forEach { runCatching { it.recycle() } }
        }
        return if (sb.isEmpty()) null else sb.toString()
    }

    /**
     * 点击 + 效果观察。v0.23.2：**移除自动补发第二击**。
     * 2026-09-09 抖音分享页实证：选中好友只是打个勾，不改变无障碍树结构——指纹比对误判「没点中」，
     * 补发的第二击把刚选中的又取消了（用户看到「点了自动取消」）；对开关/选择类控件，
     * 双击=打开再关闭，危害远大于偶发漏点。新原则：像人一样点一下就完，
     * 没点中用户看得到、再说一次编号即可。指纹仅记日志供诊断。
     * 2026-09-30 GUARDRAILS C.2 修复：观察从主线程 sleep(250) 改为 postDelayed 异步比对——
     * 比对结果仅诊断日志（本就不影响返回值），主线程零阻塞；返回语义=手势派发结果不变。
     */
    private fun tapWithVerify(x: Float, y: Float, what: String): Boolean {
        val before = windowFingerprint()
        val dispatched = tapAt(x, y)
        if (!dispatched) return false
        if (before != null) {
            mainHandler.postDelayed({
                val after = windowFingerprint()
                if (after != null && before == after) {
                    Log.i(TAG, "点击后界面未见结构变化（可能是选择/开关类控件）：$what，不补发")
                }
            }, 250L)
        }
        return true
    }

    private data class TextTarget(val point: Pair<Float, Float>, val popup: NumberPopupWindows.Window?)

    /** 2026-11-24：朋友圈菜单在活动根之外。上层的精确项优先，盖住的下层文字不能点。 */
    private fun textCenter(target: String, onMissing: (() -> Unit)? = null): TextTarget? {
        if (target.isBlank()) return null
        val root = rootInActiveWindow ?: run {
            Log.w(TAG, "文字定位失败：拿不到当前窗口")
            return null
        }
        val windows = readInteractiveWindows()
        val popups = labelPopups(root.windowId, windows)
        val popupBounds = popups.map { it.geometry }
        val screen = realScreenRect()
        val momentsComment = popups.isNotEmpty() && MomentsCommentMenu.isCommentRequest(
            root.packageName?.toString(),
            windows.firstOrNull { it.id == root.windowId }?.title?.toString(), target,
        )
        val name = TextWindowSearch.Name(target)
        val ranks = mutableMapOf<LabelTarget, Int>()
        if (labelsVisible && numberSnapshot?.windowId == root.windowId &&
            numberSnapshot?.packageName == root.packageName?.toString()) {
            labelTargets.forEachIndexed { index, button -> ranks.putIfAbsent(button, index + 1) }
        }
        val matches = sequence<TextWindowSearch.Matches<TextTarget>> {
            for (popup in popups.take(MAX_NUMBER_POPUPS)) {
                val menu = popupRoot(popup, root)
                if (menu == null) yield(TextWindowSearch.Matches(complete = false))
                else yield(findTextMatches(menu, name, popup.geometry, popupBounds, screen, ranks))
            }
            if (momentsComment || popups.size > MAX_NUMBER_POPUPS) {
                yield(TextWindowSearch.Matches(complete = false))
            } else {
                yield(findTextMatches(root, name, null, popupBounds, screen, ranks))
            }
        }
        val result = TextWindowSearch.select(matches, ranks.isNotEmpty())
        val found = result.target
        if (found == null) {
            if (result.missing) onMissing?.invoke()
            Log.w(TAG, "文字定位：未找到可点的位置")
            return null
        }
        if (popups.isNotEmpty()) {
            val currentPopups = labelPopups(root.windowId, readInteractiveWindows()).map { it.geometry }
            val (x, y) = found.point
            if (rootInActiveWindow?.windowId != root.windowId ||
                !NumberPopupWindows.acceptsPoint(currentPopups, found.popup, x, y)) return null
        }
        return found
    }

    private fun findTextMatches(
        root: AccessibilityNodeInfo,
        name: TextWindowSearch.Name,
        popup: NumberPopupWindows.Window?,
        popups: List<NumberPopupWindows.Window>,
        screen: RectF,
        ranks: Map<LabelTarget, Int>,
    ): TextWindowSearch.Matches<TextTarget> {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val namedIcons = mutableListOf<AccessibilityNodeInfo>()
        val limit = if (popup != null) LabelScanLimit(MAX_POPUP_TREE_VISITS) else null
        val complete = runCatching { collectByText(root, name, nodes, namedIcons, limit = limit) }.isSuccess
        if (!complete || limit?.exhausted == true) return TextWindowSearch.Matches(complete = false)

        // 微信朋友圈的菜单只在 Android 的直接查词接口里提供「评论」文字。
        // 合并两种来源后再挑编号，以免先读到的按钮抢在较小编号之前。
        val menuLabels = if (popup == null) emptyList() else runCatching {
            val direct = root.findAccessibilityNodeInfosByText(name.spoken)
            val labels = if (name.query == name.spoken) direct
                else direct + root.findAccessibilityNodeInfosByText(name.query)
            labels.filter {
                it.windowId == root.windowId && it.isVisibleToUser && name.matches(it.text, it.contentDescription)
            }
        }.getOrElse { return TextWindowSearch.Matches(complete = false) }

        fun bounds(rect: Rect) = NumberBadgeLayout.Bounds(
            rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat(),
        )
        fun firstHit(candidates: List<AccessibilityNodeInfo>) = TextWindowSearch.first(candidates.distinct().mapNotNull { node ->
            if (!node.isVisibleToUser || !node.isEnabled || node.windowId != root.windowId) return@mapNotNull null
            val label = Rect().also(node::getBoundsInScreen)
            if (label.isEmpty || !screen.contains(label.exactCenterX(), label.exactCenterY()) ||
                !NumberPopupWindows.acceptsPoint(popups, popup, label.exactCenterX(), label.exactCenterY()))
                return@mapNotNull null
            val button = findClickableAncestor(node)
            if (button != null && (!button.isEnabled || !button.isVisibleToUser || button.windowId != node.windowId))
                return@mapNotNull null
            val rect = if (button == null) label else Rect().also(button::getBoundsInScreen)
            val point = if (popup != null && button != null) {
                NumberPopupWindows.textButtonPoint(popups, popup, bounds(label), bounds(rect)) ?: return@mapNotNull null
            } else rect.exactCenterX() to rect.exactCenterY()
            if (rect.isEmpty || !screen.contains(point.first, point.second) ||
                !NumberPopupWindows.acceptsPoint(popups, popup, point.first, point.second)) return@mapNotNull null
            val number = ranks[LabelTarget(rect, popup)] ?: ranks[LabelTarget(label, popup)]
            TextWindowSearch.Hit(TextTarget(point, popup), number, rect.top, rect.left)
        })
        val direct = nodes + menuLabels
        return TextWindowSearch.Matches(firstHit(direct) ?: firstHit(namedIcons), direct.isNotEmpty() || namedIcons.isNotEmpty())
    }

    /** 根据文字点击：遍历无障碍树找 text/内容描述 匹配的节点，点它（或最近可点击祖先）。
     *  2026-09-30 执行反馈分层轮：识别回调本就在主线程（onRecognized 经 handler.post），
     *  旧实现把点击 post 到队列尾再立即返回 true——VoiceService 随即读 lastTextTapPoint
     *  时排队的点击还没跑，读到的是上一次的坐标（用户实锤：点击A→点击B→重复一次 重复到 A）。
     *  修法与 doTapLabel 同款：主线程同步执行（返回=手势派发+指纹观察的真实结果）；
     *  **点位在目标确定时同步登记**（要重复的就是本次目标，与排队无关）；非主线程兜底 post。
     */
    private fun doTapText(target: String): Boolean {
        return doTapTextDetailed(target) == SilentCommandRecovery.TextTapStatus.DISPATCHED
    }

    private fun doTapTextDetailed(target: String): SilentCommandRecovery.TextTapStatus {
        var missing = false
        val located = textCenter(target) { missing = true } ?: run {
            if (!missing) return SilentCommandRecovery.TextTapStatus.UNAVAILABLE
            if (openNamedHomeApp(target)) {
                lastTextTapPoint = null
                actionLabelRefresh.onDispatched(true)
                return SilentCommandRecovery.TextTapStatus.DISPATCHED
            }
            return SilentCommandRecovery.TextTapStatus.NOT_FOUND
        }
        val c = located.point
        lastTextTapPoint = c.takeIf { located.popup == null } // 菜单关闭后这个点可能是另一项操作
        if (android.os.Looper.myLooper() == mainLooper) {
            val step = if (shortcutController.acceptsVoiceSteps) shortcutController.describePoint(c.first.toInt(),c.second.toInt()) else null
            val ok = tapWithVerify(c.first, c.second, "文字「$target」")
            if (ok && step != null) shortcutController.numberTapped(step,c.first.toInt(),c.second.toInt())
            Log.i(TAG, "文字点击「$target」@(${c.first.toInt()},${c.second.toInt()}) -> $ok")
            return if (ok) SilentCommandRecovery.TextTapStatus.DISPATCHED else SilentCommandRecovery.TextTapStatus.FAILED
        }
        mainHandler.post {
            val step = if (shortcutController.acceptsVoiceSteps) shortcutController.describePoint(c.first.toInt(),c.second.toInt()) else null
            val ok = tapWithVerify(c.first, c.second, "文字「$target」")
            if (ok && step != null) shortcutController.numberTapped(step,c.first.toInt(),c.second.toInt())
            Log.i(TAG, "文字点击「$target」@(${c.first.toInt()},${c.second.toInt()}) -> $ok")
        }
        return SilentCommandRecovery.TextTapStatus.DISPATCHED // 已排队；不得再走声音救回
    }

    /** 根据文字长按：遍历无障碍树找 text 匹配节点，长按它（或最近可点击祖先）。
     *  2026-09-30：主线程同步执行（同 doTapText 模式）——返回=手势派发结果；
     *  非主线程兜底 post 返回 true=已找到目标并排队。 */
    private fun doLongPressText(target: String): Boolean {
        val located = textCenter(target) ?: return false
        val c = located.point
        lastLongPressPoint = c.takeIf { located.popup == null }
        if (android.os.Looper.myLooper() == mainLooper) {
            val ok = longPressAt(c.first, c.second)
            Log.i(TAG, "文字长按「$target」@(${c.first.toInt()},${c.second.toInt()}) -> $ok")
            return ok
        }
        mainHandler.post {
            val ok = longPressAt(c.first, c.second)
            Log.i(TAG, "文字长按「$target」@(${c.first.toInt()},${c.second.toInt()}) -> $ok")
        }
        return true
    }

    private fun openNamedHomeApp(name: String): Boolean = runCatching {
        val root = rootInActiveWindow ?: return false
        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName ?: return false
        if (root.packageName?.toString() != home || labelPopups(root.windowId, readInteractiveWindows()).isNotEmpty())
            return false
        val launcher = getSystemService(LauncherApps::class.java)
        val profile = android.os.Process.myUserHandle()
        val entry = launcher.getActivityList(null, profile).singleOrNull {
            it.label.toString().trim().equals(name, ignoreCase = true)
        } ?: return false
        if (rootInActiveWindow?.windowId != root.windowId) return false
        launcher.startMainActivity(entry.componentName, profile, null, null)
        shortcutController.launched(entry.componentName, name)
        true
    }.getOrDefault(false)

    /** 找自己或最近的可点击祖先节点 */
    private fun findClickableAncestor(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var cur = node
        var depth = 0
        while (cur != null && depth++ <= MAX_TREE_DEPTH) {
            if (cur.isClickable) return cur
            cur = cur.parent
        }
        return null
    }

    /** 只收集完整同名按钮；装饰不影响中文名，额外的文字、字母或数字均须读出。 */
    private fun collectByText(
        node: AccessibilityNodeInfo,
        name: TextWindowSearch.Name,
        exact: MutableList<AccessibilityNodeInfo>,
        namedIcons: MutableList<AccessibilityNodeInfo>,
        depth: Int = 0,
        limit: LabelScanLimit? = null,
    ) {
        if (depth > MAX_TREE_DEPTH || exact.size >= MAX_TREE_NODES) return
        if (name.matches(node.text, node.contentDescription)) exact.add(node)
        else if (node.isVisibleToUser && node.isEnabled && node.text.isNullOrBlank() && node.contentDescription.isNullOrBlank()) {
            val clickLabel = if (node.isClickable) node.actionList.firstOrNull {
                it.id == AccessibilityNodeInfo.ACTION_CLICK
            }?.label else null
            val label = if (node.isClickable) node.labeledBy else null
            if (!clickLabel.isNullOrBlank() || !label?.text.isNullOrBlank() || !label?.contentDescription.isNullOrBlank()) {
                if (name.matches(clickLabel, null) || name.matches(label?.text, label?.contentDescription)) exact.add(node)
            } else if (name.matchesResource(node.viewIdResourceName)) {
                val owner = findClickableAncestor(node)
                if (owner != null && owner.isEnabled && owner.isVisibleToUser &&
                    owner.text.isNullOrBlank() && owner.contentDescription.isNullOrBlank()) namedIcons.add(node)
            }
        }
        for (i in 0 until node.childCount) {
            if (limit?.takeChild() == false) break
            val child = node.getChild(i) ?: continue
            collectByText(child, name, exact, namedIcons, depth + 1, limit)
        }
    }

    private fun removeLabelsOverlay() {
        numberSnapshot = null
        labelsOverlayView?.let { runCatching { windowManager?.removeView(it) } }
        labelsOverlayView = null
        labelTargets = emptyList()   // 覆盖层摘除，快照同步作废
    }

    // ===== 网格（元素识别不到的兜底，逐级缩小定位） =====

    private fun doShowGrid(): Boolean {
        if (Looper.myLooper() != mainLooper) return mainHandler.post { doShowGrid() }
        return displayPage(VoiceGrid.Page())
    }

    private fun doLayoutGrid(request: VoiceGrid.Request): VoiceGrid? {
        val current = gridPage ?: VoiceGrid.Page()
        val screen = realScreenRect()
        val page = current.relayout(request, screen.width() > screen.height()) ?: return null
        return page.shape.takeIf { displayPage(page) }
    }

    /** 网格区域与布局同步切换。复用同一浮层，不先移除再等下一帧重建。 */
    private fun displayPage(page: VoiceGrid.Page): Boolean {
        if (labelsVisible) doHideLabels()
        val existing = gridOverlayView
        if (existing == null) {
            val wm = windowManager ?: return false
            val view = GridOverlayView(this, page)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            if (runCatching { wm.addView(view, params) }.isFailure) return false
            gridOverlayView = view
        } else existing.show(page)
        gridPage = page
        return true
    }

    private fun doZoomGrid(number: Int): Boolean {
        if (gridOverlayView?.pointOnly == true) return false
        val child = gridPage?.zoom(number) ?: return false
        return displayPage(child)
    }

    /** 点击、长按和拖动锚点统一从当前层取位置，不能拿未绘制的新层去点旧格。 */
    private fun gridPoint(number: Int?): Pair<Float, Float>? {
        val page = gridPage ?: return null
        val view = gridOverlayView ?: return null
        val area = view.target(page, number) ?: return null
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return (area.x * view.width + loc[0]) to (area.y * view.height + loc[1])
    }

    private fun doTapGridCenter() = dispatchGridPoint(null, false)
    private fun doTapGridCell(number: Int) = dispatchGridPoint(number, false)
    private fun doLongPressGridCell(number: Int) = dispatchGridPoint(number, true)

    private fun dispatchGridPoint(number: Int?, longPress: Boolean): Boolean {
        val point = gridPoint(number) ?: return false
        val ok = if (longPress) longPressAt(point.first, point.second) else tapAt(point.first, point.second)
        if (ok) lastGridTapPoint = point
        return ok
    }

    private fun doHideGrid() {
        if (Looper.myLooper() != mainLooper) { mainHandler.post { doHideGrid() }; return }
        removeGridOverlay()
    }

    private fun doGridBack(): Boolean {
        val parent = gridPage?.previous ?: return false
        return displayPage(parent)
    }

    private fun removeGridOverlay() {
        gridPage = null
        gridOverlayView?.let { runCatching { windowManager?.removeView(it) } }
        gridOverlayView = null
    }

    /** 屏幕内容变化时防抖刷新编号（300ms 合并一次） */
    private val refreshLabelsRunnable = Runnable { doShowLabelsNow() }

    /** 编号刷新重试计数：页面切换过渡期可能拿到错窗口/空树，限次重试防误保留旧编号 */
    private var labelRetryCount = 0

    /** 上一次绘制的编号位置指纹：相同说明页面稳定，无需重画 */
    private var lastLabelSig: String? = null

    /** 上一次绘制的编号指纹（位置签名）：相同则说明页面已稳定，不再重画 */

    private fun retryLabels() {
        if (labelRetryCount >= 3) return
        labelRetryCount++
        mainHandler.removeCallbacks(refreshLabelsRunnable)
        mainHandler.postDelayed(refreshLabelsRunnable, 400L)
    }

    /**
     * 屏幕内容变化时防抖刷新编号（300ms 合并一次）。
     * 注：v0.23.1 曾因「面板被打回」嫌疑加长到 1200ms，后查明真凶是点击校验的自动补发第二击
     * （见 tapWithVerify），编号层不拦截触摸、打不回面板，故还原——保持滚动后编号快速跟新。
     */
    private fun scheduleLabelsRefresh() {
        mainHandler.removeCallbacks(refreshLabelsRunnable)
        mainHandler.postDelayed(refreshLabelsRunnable, 300L)
    }

    /** 全屏透明浮层：只画元素数字编号徽章（v0.25.4 移除旧的淡网格线——那与「显示网格」命令混淆，
     *  无线条）。v0.37.5 徽章按用户拍板恢复 v0.8 经典样式：黑底圆角方块，非圆形 */
    private class LabelsOverlayView(context: Context, items: List<Rect>) : View(context) {
        private val items = items
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            // 经典黑底编号徽章：85% 黑，浅色深色页面都压得住
            color = 0xD9000000.toInt()
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // 浮层在屏幕上的实际起点（可能因状态栏产生偏移），据此补偿坐标
            val loc = IntArray(2)
            getLocationOnScreen(loc)
            val offX = loc[0]
            val offY = loc[1]
            val density = resources.displayMetrics.scaledDensity
            textPaint.textSize = 11f * density
            val fm = textPaint.fontMetrics
            // 黑底白字、小号圆角正方形标签，统一大小（v0.8 原始几何：20dp 方块 5dp 圆角）
            val size = 20f * density
            val corner = 5f * density
            val targets = items.map { r ->
                NumberBadgeLayout.Bounds(
                    (r.left - offX).toFloat(), (r.top - offY).toFloat(),
                    (r.right - offX).toFloat(), (r.bottom - offY).toFloat()
                )
            }
            val positions = NumberBadgeLayout.place(targets, width, height,
                size, 2f * resources.displayMetrics.density)
            for (idx in items.indices) {
                // 徽章优先留在目标内；多个目标锚点接近时让位给最近空槽。
                // items 与 positions 一一对应，编号点击仍使用原始目标矩形的中心。
                val position = positions[idx] ?: continue
                val cx = position.x
                val cy = position.y
                val half = size / 2f
                val left = cx - half
                val top = cy - half
                canvas.drawRoundRect(left, top, left + size, top + size, corner, corner, bgPaint)
                val ty = cy - (fm.ascent + fm.descent) / 2f
                canvas.drawText((idx + 1).toString(), cx, ty, textPaint)
            }
        }
    }
}

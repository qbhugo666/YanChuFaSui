package com.voicecontrol.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.LauncherApps
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout

internal class ShortcutController(private val service: VoiceControlService) {
    private val store = ShortcutStore(service)
    private val handler = Handler(Looper.getMainLooper())
    private val windows = service.getSystemService(WindowManager::class.java)
    private var finishButton: Button? = null
    private var toolbar: LinearLayout? = null
    private var captureView: View? = null
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { stop() }
    }
    private var watchingScreen = false
    private var demo: VoiceShortcut? = null
    private var startPoint: Pair<Int, Int>? = null
    private var startAnchor: String? = null
    private var startWindow: Int? = null
    private var spokenTap: DemonstratedTap? = null
    private var dragPending = false
    private var runner: Runnable? = null
    private var generation = 0
    val playing get() = runner != null
    private var touchMode = false
    private val cancelPointCapture = Runnable { setTouchMode(false) }
    private val homeSwipe = DemoHomeSwipe()
    private var homeOwner: String? = null
    private var toolbarParams: WindowManager.LayoutParams? = null
    private var toggle: Button? = null
    private var armed = false
    val preparing get() = demo != null && !armed
    val recording get() = demo != null && armed
    private var panel: ShortcutStep.SystemAction? = null
    private var lastPanelAction = 0L
    private var edgeInFlight = false
    private fun foreground() = service.rootInActiveWindow?.packageName?.toString()
    private fun currentOwner() = foreground()?.takeIf { it.isNotBlank() }
    private val endDemo = Runnable { finishDemo(false) }

    private fun unlocked() = service.getSystemService(PowerManager::class.java).isInteractive &&
        !service.getSystemService(KeyguardManager::class.java).isKeyguardLocked
    private fun pkg(s: VoiceShortcut) = ComponentName.unflattenFromString(s.component)?.packageName
    private fun launch(s: VoiceShortcut): Boolean = runCatching {
        if (s.component.isEmpty()) return true
        if (s.component == VoiceShortcut.HOME) return service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        launchComponent(s.component)
    }.getOrDefault(false)

    private fun launchComponent(value: String): Boolean = runCatching {
        val component = ComponentName.unflattenFromString(value) ?: return false
        service.getSystemService(LauncherApps::class.java).startMainActivity(component, android.os.Process.myUserHandle(), null, null)
        true
    }.getOrDefault(false)

    private fun toolButton(primary: Boolean = false) = Button(service).apply {
        val density = resources.displayMetrics.density
        minWidth = 0
        minimumWidth = 0
        minHeight = (48 * density).toInt()
        minimumHeight = minHeight
        textSize = 15f
        isAllCaps = false
        setTextColor(if (primary) Color.WHITE else service.getColor(R.color.text_primary))
        setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 16 * density
            setColor(service.getColor(if (primary) R.color.accent_brand else R.color.neu_bg))
        }
    }

    fun beginDemo(s: VoiceShortcut): Boolean {
        stop()
        if (!unlocked()) return false
        val button = toolButton(primary = true).apply {
            text = "开始录制"
            setOnClickListener { if (preparing) startCapture() else finishDemo(true) }
        }
        val params = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (service.resources.displayMetrics.density * 54).toInt()
        }
        if (!runCatching {
                val bar = LinearLayout(service).apply {
                    addView(button)
                    addView(toolButton().apply { text = "取消示范"; setOnClickListener { finishDemo(true) } })
                }
                windows.addView(bar, params)
                toolbar = bar
                toolbarParams = params
                finishButton = button
                demo = s
                service.registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
                watchingScreen = true
                launch(s)
            }.getOrDefault(false)) {
            finishDemo(false)
            return false
        }
        handler.postDelayed(endDemo, 10 * 60_000L)
        return true
    }

    fun finishDemo(review: Boolean) {
        val wasRecording = demo != null
        armed = false
        touchMode = false
        handler.removeCallbacks(cancelPointCapture)
        homeSwipe.reset()
        homeOwner = null
        toggle = null
        toolbarParams = null
        panel = null
        lastPanelAction = 0L
        edgeInFlight = false
        demo = null
        startPoint = null
        spokenTap = null
        dragPending = false
        handler.removeCallbacks(endDemo)
        if (wasRecording) runCatching { service.listenForDemoClicks(false) }
        clearDragCapture()
        if (watchingScreen) runCatching { service.unregisterReceiver(screenOff) }
        watchingScreen = false
        toolbar?.let { runCatching { windows.removeView(it) } }
        toolbar = null
        finishButton = null
        if (review && wasRecording && unlocked()) service.startActivity(Intent(service, ShortcutActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }

    fun startCapture(): String {
        if (!preparing || !unlocked()) return "请先开始示范"
        val bar = toolbar ?: return "工具栏不可用"
        armed = true
        homeOwner = service.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        panel = systemPanel(null)
        service.listenForDemoClicks(true)
        finishButton?.text = "完成录制"
        bar.removeViewAt(1)
        toggle = toolButton().apply {
            setOnClickListener { setTouchMode(!touchMode) }
            bar.addView(this)
        }
        bar.addView(toolButton().apply {
            text = "系统操作"
            setOnClickListener {
                val menu = android.widget.PopupMenu(service, this)
                ShortcutStep.SystemAction.values().forEach { action ->
                    menu.menu.add(action.label).setOnMenuItemClickListener {
                        if (recording && unlocked()) VoiceControlService.execute(action.command)
                        true
                    }
                }
                menu.show()
            }
        })
        setTouchMode(false)
        return "正在录制，完成后可以调整步骤"
    }

    fun setTouchMode(enabled: Boolean) {
        if (enabled && (!recording || dragPending)) return
        if (touchMode == enabled && toggle?.text?.isNotEmpty() == true) return
        touchMode = enabled
        toggle?.text = if (enabled) "取消取点" else "定点手势"
        handler.removeCallbacks(cancelPointCapture)
        if (enabled) {
            captureDrag()
            if (captureView == null) setTouchMode(false)
            else handler.postDelayed(cancelPointCapture, 15_000L)
        } else clearDragCapture()
    }

    fun scrolled(event: AccessibilityEvent) {
        if (!recording || touchMode || dragPending || android.os.Build.VERSION.SDK_INT < 28) return
        val owner = homeOwner ?: return
        if (event.packageName?.toString() != owner || !unlocked()) return
        val command = homeSwipe.observe(event.scrollDeltaX, event.scrollDeltaY, event.eventTime,
            android.view.ViewConfiguration.get(service).scaledTouchSlop) ?: return
        if (currentOwner() == owner) append(ShortcutStep.Swipe(command, owner))
    }

    fun systemDispatched(command: String) {
        if (!recording) return
        if (command in ShortcutStep.swipeNames) {
            currentOwner()?.let { owner ->
                if (owner == homeOwner && command in setOf("swipe_left", "swipe_right"))
                    homeSwipe.ignoreThrough(SystemClock.uptimeMillis() + 900, if (command == "swipe_left") 1 else -1)
                append(ShortcutStep.Swipe(command, owner))
            }
            return
        }
        val action = ShortcutStep.SystemAction.values().firstOrNull { it.command == command } ?: return
        if (action == ShortcutStep.SystemAction.NOTIFICATIONS || action == ShortcutStep.SystemAction.CONTROLS) {
            panel = action
            lastPanelAction = SystemClock.uptimeMillis()
        }
        append(ShortcutStep.System(action))
    }

    private fun systemPanel(event: AccessibilityEvent?): ShortcutStep.SystemAction? {
        val root = service.rootInActiveWindow ?: return null
        try {
            if (root.packageName?.toString() != "com.android.systemui") return null
            val eventClass = event?.className?.toString().orEmpty().lowercase()
            val title = event?.text?.singleOrNull()?.toString()?.trim()?.lowercase()
            if ("controlcenter" in eventClass || title in setOf("控制中心", "control center", "quick settings"))
                return ShortcutStep.SystemAction.CONTROLS
            if ("notificationshade" in eventClass || title in setOf("通知栏", "通知中心", "notification shade"))
                return ShortcutStep.SystemAction.NOTIFICATIONS
            fun visible(id: String): Boolean {
                val nodes = root.findAccessibilityNodeInfosByViewId("com.android.systemui:id/$id").orEmpty()
                return try { nodes.any { it.isVisibleToUser } } finally { nodes.forEach { it.recycle() } }
            }
            return when {
                visible("control_center_panel") -> ShortcutStep.SystemAction.CONTROLS
                visible("notification_stack_scroller") -> ShortcutStep.SystemAction.NOTIFICATIONS
                visible("qs_panel") -> ShortcutStep.SystemAction.CONTROLS
                else -> null
            }
        } finally { root.recycle() }
    }

    fun panelChanged(event: AccessibilityEvent) {
        if (!recording || !unlocked() || event.packageName?.toString() == service.packageName) return
        val action = systemPanel(event)
        if (!edgeInFlight && action != null && action != panel && SystemClock.uptimeMillis() - lastPanelAction > 900)
            append(ShortcutStep.System(action))
        if (action != null || foreground() != "com.android.systemui") panel = action
    }

    private fun clearDragCapture() {
        val old = captureView
        captureView = null
        old?.let { runCatching { windows.removeViewImmediate(it) } }
    }

    private fun captureDrag() {
        val s = demo ?: return
        if (!touchMode || captureView != null || !recording || !unlocked()) return
        val overlay = View(service).apply { setBackgroundColor(Color.TRANSPARENT) }
        var down: Pair<Int, Int>? = null
        var marker: String? = null
        var window: Int? = null
        overlay.setOnTouchListener { _, event ->
            val p = event.rawX.toInt() to event.rawY.toInt()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    handler.removeCallbacks(cancelPointCapture)
                    down = p
                    window = service.shortcutWindowAt(p.first, p.second)?.id
                    marker = service.shortcutAnchor(p.first, p.second)
                }
                MotionEvent.ACTION_UP -> {
                    setTouchMode(false)
                    val from = down
                    val size = service.shortcutScreenSize()
                    val edge = from?.let { ShortcutStep.edgePull(it.first, it.second, p.first, p.second,
                        size.first, size.second, (service.resources.displayMetrics.density * 30).toInt()) }
                    if (edge != null && unlocked()) {
                        val token = generation
                        edgeInFlight = true
                        dragPending = true
                        if (!send(from, p, 420L) { ok ->
                            if (token == generation && recording) {
                                dragPending = false
                                edgeInFlight = false
                                if (ok) {
                                    lastPanelAction = SystemClock.uptimeMillis()
                                    append(edge)
                                }
                            }
                        }) { edgeInFlight = false; dragPending = false }
                    } else if (from != null && marker != null && service.shortcutWindowAt(from.first, from.second)?.id == window) {
                        val slop = android.view.ViewConfiguration.get(service).scaledTouchSlop
                        val to = if (kotlin.math.abs(from.first - p.first) <= slop && kotlin.math.abs(from.second - p.second) <= slop) from else p
                        VoiceControlService.updateBar(recordDrag(s, from, to, marker!!))
                    } else VoiceControlService.updateBar("未能确认位置，请重新示范")
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> if (captureView === overlay) {
                    setTouchMode(false)
                }
            }
            true
        }
        val params = WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
        if (runCatching { windows.addView(overlay, params) }.isSuccess) {
            captureView = overlay
            toolbar?.let { bar ->
                runCatching {
                    windows.removeViewImmediate(bar)
                    windows.addView(bar, toolbarParams)
                }.onFailure { finishDemo(true) }
            }
        }
    }

    private fun append(step: ShortcutStep) {
        val s = demo ?: return
        if (s.steps.size >= VoiceShortcut.LIMIT) {
            finishDemo(true)
            VoiceControlService.updateBar("步骤已满，请检查录制结果")
            return
        }
        val resolved = if (step is ShortcutStep.Tap) launcherStep(step) ?: step else step
        val updated = s.copy(steps = s.steps + resolved)
        demo = updated
        store.draft = updated
        finishButton?.text = "完成录制 · ${updated.steps.size}"
    }

    private fun launcherStep(tap: ShortcutStep.Tap): ShortcutStep.OpenApp? = runCatching {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val pkg = service.packageManager.resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        if (tap.owner != pkg) return null
        val entry = service.getSystemService(LauncherApps::class.java)
            .getActivityList(null, android.os.Process.myUserHandle()).singleOrNull {
                it.label.toString().trim().equals(tap.label, ignoreCase = true)
            } ?: return null
        ShortcutStep.OpenApp(entry.componentName.flattenToString(), tap.label)
    }.getOrNull()

    fun launched(component: ComponentName, name: String) {
        if (recording) append(ShortcutStep.OpenApp(component.flattenToString(), name))
    }

    fun clicked(event: AccessibilityEvent) {
        val owner = event.packageName?.toString() ?: return
        if (!recording || touchMode || dragPending || owner == service.packageName || event.isPassword || !unlocked()) return
        var button: ShortcutStep.ButtonAt? = null
        val node = event.source
        val label = try {
            if (node?.isPassword == true || node?.isEditable == true) return
            val name = sequenceOf(node?.contentDescription, node?.text, event.contentDescription, event.text.singleOrNull())
                .mapNotNull { it?.toString()?.trim() }.firstOrNull { it.length in 1..80 }
            val tap = spokenTap
            if (tap != null && tap.isReceipt(event.eventTime,
                    node?.let { Rect().also(it::getBoundsInScreen).contains(tap.x, tap.y) }, name)) {
                spokenTap = null
                return
            }
            if (name == null && node != null) {
                val rect = Rect().also(node::getBoundsInScreen)
                val size = service.shortcutScreenSize()
                if (rect.centerX() in 0 until size.first && rect.centerY() in 0 until size.second && !rect.isEmpty)
                    button = ShortcutStep.ButtonAt(owner, node.viewIdResourceName.orEmpty(), node.className?.toString().orEmpty(),
                        rect.centerX(), rect.centerY(), size.first, size.second)
            }
            name
        } finally { node?.recycle() }
        if (label != null) append(ShortcutStep.Tap(label, owner))
        else if (button != null) append(button)
        else VoiceControlService.updateBar("这个按钮没有名称，可以用「定点手势」录一次")
    }

    fun spokenClick(label: String, point: Pair<Float, Float>) {
        val owner = currentOwner() ?: return
        if (!recording || label.length !in 1..80 || owner == service.packageName) return
        spokenTap = DemonstratedTap(label, point.first.toInt(), point.second.toInt(), SystemClock.uptimeMillis())
        append(ShortcutStep.Tap(label, owner))
    }

    fun describePoint(x: Int, y: Int): ShortcutStep? {
        val window = service.shortcutWindowAt(x, y) ?: return null
        val owner = window.root?.packageName?.toString() ?: return null
        val anchor = service.shortcutAnchor(x, y) ?: return null
        service.shortcutLabelAt(x, y)?.let { return ShortcutStep.Tap(it, owner) }
        val size = service.shortcutScreenSize()
        return ShortcutStep.ButtonAt(owner, anchor, "@anchor", x, y, size.first, size.second)
    }

    fun numberTapped(step: ShortcutStep, x: Int, y: Int) {
        if (!recording) return
        spokenTap = DemonstratedTap((step as? ShortcutStep.Tap)?.label.orEmpty(), x, y, SystemClock.uptimeMillis())
        append(step)
    }

    fun markDrag(end: Boolean): String {
        val s = demo ?: return "请先开始示范"
        val root = service.rootInActiveWindow ?: return "当前页面尚未就绪"
        val point = service.shortcutGridPoint() ?: return "请先显示网格，用数字选好位置"
        if (!end) {
            val anchor = service.shortcutAnchor(point.first, point.second) ?: return "起点缺少可核对的页面标记"
            startPoint = point
            startAnchor = anchor
            startWindow = root.windowId
            VoiceControlService.showGrid()
            return "起点已记住，用网格选终点，再说「拖动终点」"
        }
        val start = startPoint ?: return "请先说「拖动起点」"
        if (root.windowId != startWindow || service.shortcutAnchor(start.first, start.second) != startAnchor)
            return "页面已变化，请重新选起点"
        startPoint = null
        VoiceControlService.hideGrid()
        return recordDrag(s, start, point, startAnchor ?: return "请重新选起点")
    }

    private fun recordDrag(s: VoiceShortcut, start: Pair<Int, Int>, point: Pair<Int, Int>, anchor: String): String {
        val size = service.shortcutScreenSize()
        val owner = service.shortcutWindowAt(start.first, start.second)?.root?.packageName?.toString() ?: return "页面未就绪"
        if (!unlocked() ||
            service.shortcutAnchor(start.first, start.second) != anchor) return "页面已变化，请重新示范"
        val drag = ShortcutStep.Drag(start.first, start.second, point.first, point.second,
            size.first, size.second, anchor, owner)
        val tap = start == point
        if ((!tap && !drag.valid()) || s.steps.size >= VoiceShortcut.LIMIT) return "未录入，请检查起点、终点或步骤数量"
        if (dragPending) return "正在示范拖动"
        val label = if (tap) service.shortcutLabelAt(start.first, start.second) else null
        dragPending = true
        val token = generation
        val accepted = send(start, point, if (tap) 60L else 520L) { ok ->
            if (generation != token || !recording) return@send
            dragPending = false
            if (ok && tap) spokenTap = DemonstratedTap(label.orEmpty(), start.first, start.second, SystemClock.uptimeMillis())
            if (ok && owner == homeOwner && start.first != point.first)
                homeSwipe.ignoreThrough(SystemClock.uptimeMillis() + 400, start.first.compareTo(point.first))
            if (ok && label != null) append(ShortcutStep.Tap(label, owner))
            else if (ok && tap) append(ShortcutStep.ButtonAt(owner, anchor, "@anchor", start.first, start.second, size.first, size.second))
            else if (ok) append(drag)
        }
        if (!accepted) dragPending = false
        return if (accepted) "正在示范手势" else "手势未执行"
    }

    fun stop() {
        generation++
        runner?.let(handler::removeCallbacks)
        runner = null
        finishDemo(false)
    }

    private fun send(from: Pair<Int, Int>, to: Pair<Int, Int>, duration: Long, done: (Boolean) -> Unit): Boolean {
        val path = Path().apply {
            moveTo(from.first.toFloat(), from.second.toFloat())
            lineTo(to.first.toFloat(), to.second.toFloat())
        }
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build()
        return runCatching {
            service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) { done(true) }
                override fun onCancelled(gestureDescription: GestureDescription) { done(false) }
            }, handler)
        }.getOrDefault(false)
    }

    fun play(s: VoiceShortcut, alive: () -> Boolean, allowAction: () -> Boolean, delayForSlot: () -> Long): String {
        stop()
        if (delayForSlot() > 0) return "刚刚操作较多，请稍后再说"
        if (!unlocked() || !alive() || (s.component.isNotEmpty() && (!allowAction() || !launch(s)))) return "无法启动「${s.app}」"
        if (s.steps.isEmpty()) return "已打开「${s.app}」"
        val token = generation
        var index = 0
        var gate = ShortcutStepGate(SystemClock.elapsedRealtime())
        fun finish(message: String) {
            stop()
            VoiceControlService.updateBar(message)
            SessionState.lastMatch = message
        }
        val tick = object : Runnable {
            override fun run() {
                if (generation != token || !alive() || !unlocked()) { if (generation == token) stop(); return }
                val step = s.steps[index]
                val active = service.rootInActiveWindow?.packageName?.toString()
                val system = step as? ShortcutStep.System
                val expected = step.ownerOr(pkg(s))
                val here = step is ShortcutStep.OpenApp || step is ShortcutStep.PullShade || system != null || (expected != null && active == expected)
                val target = if (!here) null else when (step) {
                    is ShortcutStep.System, is ShortcutStep.OpenApp, is ShortcutStep.Swipe -> 0 to 0
                    is ShortcutStep.PullShade -> service.shortcutScreenSize().let { (if (step.right) it.first * 3 / 4 else it.first / 4) to 1 }
                    is ShortcutStep.ButtonAt -> service.shortcutButtonPoint(step)
                    is ShortcutStep.Tap -> service.shortcutTextPoint(step.label)
                    is ShortcutStep.Drag -> if (service.shortcutScreenSize() == (step.width to step.height) &&
                        service.shortcutAnchor(step.x, step.y) == step.anchor) step.x to step.y else null
                }
                when (gate.observe(target, SystemClock.elapsedRealtime())) {
                    ShortcutStepGate.Decision.TIMEOUT -> { finish("已停在第 ${index + 1} 步 · ${step.title()}"); return }
                    ShortcutStepGate.Decision.IN_FLIGHT -> return
                    ShortcutStepGate.Decision.WAIT -> {
                        handler.postDelayed(this, if (target == null) 650L else 250L)
                        return
                    }
                    ShortcutStepGate.Decision.READY -> if (target == null) return
                }
                val delay = delayForSlot()
                if (delay > 0) {
                    gate.invalidate()
                    handler.postDelayed(this, delay)
                    return
                }
                if (!allowAction() || token != generation) { if (generation == token) stop(); return }
                val end = if (step is ShortcutStep.Drag) step.endX to step.endY else target
                gate.dispatched()
                handler.postDelayed(this, gate.delayForCompletion(SystemClock.elapsedRealtime()))
                fun advance(completed: Boolean) {
                    if (generation != token) return
                    handler.removeCallbacks(this)
                    if (!completed) { finish("第 ${index + 1} 步被中断"); return }
                    service.shortcutGestureFinished()
                    index++
                    if (index == s.steps.size) { finish("已完成「${s.name}」"); return }
                    gate = ShortcutStepGate(SystemClock.elapsedRealtime())
                    handler.postDelayed(this, 350L)
                }
                val ok = when {
                    system != null -> VoiceControlService.execute(system.action.command).also { if (it) advance(true) }
                    step is ShortcutStep.OpenApp -> launchComponent(step.component).also { if (it) advance(true) }
                    step is ShortcutStep.PullShade -> send(target, target.first to service.shortcutScreenSize().second / 2, 420L, ::advance)
                    step is ShortcutStep.Swipe -> VoiceControlService.execute(step.command).also {
                        if (it) handler.postDelayed({ advance(true) }, 650L)
                    }
                    else -> send(target, end, if (step is ShortcutStep.Drag) 520L else 60L, ::advance)
                }
                if (!ok) finish("第 ${index + 1} 步未执行")
            }
        }
        runner = tick
        handler.post(tick)
        return "正在执行「${s.name}」"
    }

}

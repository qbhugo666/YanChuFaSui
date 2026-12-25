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
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import kotlin.math.roundToInt

internal class ShortcutController(private val service: VoiceControlService) {
    private val store = ShortcutStore(service)
    private val handler = Handler(Looper.getMainLooper())
    private val targets = ShortcutTargets(service)
    private val gestures = ShortcutGesturePlayer(service,handler)
    private var phase = RecorderPhase.IDLE
    private var capsule: ShortcutRecorderCapsule? = null
    private var demo: VoiceShortcut? = null
    private var generation = 0
    private var runner: Runnable? = null
    private var watchingScreen = false
    private var startPoint: Pair<Int,Int>? = null
    private var startTarget: StepTarget? = null
    private var startWindow: Int? = null
    private var dragPending = false
    private val panelWindows = SystemPanelWindows(service)
    private val panels = PanelTransitions()
    private val panelChecks = PanelChecks(handler, ::observePanel)
    private var spokenTap: DemonstratedTap? = null
    private var receiptOwner = ""
    private data class VoiceSwipe(val step: ShortcutStep.Swipe, val started: Long, var target: StepTarget? = null)
    private var voiceSwipe: VoiceSwipe? = null
    private var relayEcho: GestureEcho? = null
    private var nativeSince = 0L
    private var lastStepAt = -1L
    private val navigation = ShortcutNavigation()
    private var homePackage: String? = null
    private fun resolveHomePackage(): String? =
        service.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    private val launchEntries = android.util.LruCache<String, ShortcutStep.OpenApp>(24)
    private var recordingFloor = 0
    private val returns = InferredReturn()
    private var spokenBackAt = -1L
    private var windowRetry: Runnable? = null
    // Some launchers publish the new activity after the event window has disappeared.
    // During native recording only, check the active root's package without scanning its tree.
    private val checkForeground = object : Runnable {
        override fun run() {
            if (!recording) return
            if (unlocked()) {
                targets.changedActiveApp(navigation.owner)?.let { observeWindow(it, SystemClock.uptimeMillis()) }
            }
            handler.postDelayed(this, 500)
        }
    }
    private val commitReturn = Runnable { flushReturn() }
    private var continuousPrecision = false
    private var spokenRelay = false
    private var spokenRelayStep: ShortcutStep? = null
    private var pendingPage: StepPage? = null
    private var pendingAction: ShortcutStep? = null
    private var relayPage: StepPage? = null
    private var afterRelay: RecorderControl? = null
    private var relayWindowStart = 0L
    private val confirmPage = Runnable { applyCheckpoint() }
    private val events = ShortcutEventRecorder(handler, targets, ::refreshCapsule, ::nativeBack) { action -> if (recording) appendCaptured(action) }
    private val proxy = SingleGestureProxy(service,handler,targets,gestures,{ next ->
        if (next == RecorderPhase.RELAYING) relayWindowStart = SystemClock.uptimeMillis()
        changePhase(next)
    }, { demo != null && unlocked() }, { x, y -> capsule?.covers(x, y) == true },
        { checkNotNull(capsule).front() }, ::proxyEnded)
    val playing get() = runner != null
    val preparing get() = phase == RecorderPhase.READY
    val recording get() = phase == RecorderPhase.NATIVE
    val demonstrating get() = demo != null
    val inPrecision get() = continuousPrecision
    val acceptsVoiceSteps get() = recording || phase == RecorderPhase.ARMED || spokenRelay

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { stop() }
    }
    private val endDemo = Runnable { finishDemo(false) }
    private fun foreground() = service.rootInActiveWindow?.let { try { it.packageName?.toString() } finally { it.recycle() } }
    private fun currentOwner() = foreground()?.takeIf { it.isNotBlank() }
    private fun changePhase(s: RecorderPhase) {
        phase = s
        if (s == RecorderPhase.NATIVE) nativeSince = SystemClock.uptimeMillis()
        refreshCapsule()
    }
    private fun refreshCapsule() {
        val count = (demo?.steps?.size ?: 0) + if (recording && events.pending) 1 else 0
        capsule?.update(phase, count.coerceAtMost(VoiceShortcut.LIMIT))
    }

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

    fun beginDemo(s: VoiceShortcut): Boolean {
        stop()
        if (!unlocked()) return false
        demo = s
        val ui = ShortcutRecorderCapsule(service,{ control(it) },{ if (recording) VoiceControlService.execute(it) })
        capsule = ui
        val started = runCatching {
            changePhase(RecorderPhase.READY)
            ui.show()
            service.registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
            watchingScreen = true
            launch(s)
        }.getOrDefault(false)
        if (!started) { finishDemo(false); return false }
        handler.postDelayed(endDemo,10*60_000L)
        return true
    }

    fun finishDemo(review: Boolean) {
        if (!demonstrating) return
        if (recording) { panelChecks.flush(); events.flush(); flushReturn() }
        panelChecks.cancel()
        applyCheckpoint()
        clearNavigation()
        continuousPrecision = false
        spokenRelay = false
        spokenRelayStep = null
        generation++
        phase = RecorderPhase.IDLE
        demo = null
        proxy.close()
        events.reset()
        handler.removeCallbacks(endDemo)
        handler.removeCallbacks(confirmPage)
        pendingPage = null
        pendingAction = null
        relayPage = null
        afterRelay = null
        startPoint = null
        startTarget = null
        spokenTap = null
        relayEcho = null
        voiceSwipe = null
        lastStepAt = -1L
        dragPending = false
        panelWindows.clearHint()
        runCatching { service.listenForDemoClicks(false) }
        if (watchingScreen) runCatching { service.unregisterReceiver(screenOff) }
        watchingScreen = false
        capsule?.let { runCatching { it.close() } }
        capsule = null
        if (review && unlocked()) service.startActivity(Intent(service,ShortcutActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }

    fun control(c: RecorderControl): String {
        if (!demonstrating) return "请先开始示范"
        if (phase == RecorderPhase.RELAYING && c in setOf(RecorderControl.FINISH, RecorderControl.PAUSE, RecorderControl.CANCEL)) {
            if (afterRelay != RecorderControl.FINISH) afterRelay = c
            return when (afterRelay) {
                RecorderControl.FINISH -> "本步后完成"
                RecorderControl.PAUSE -> "本步后暂停"
                else -> "本步后回到常规"
            }
        }
        when (c) {
            RecorderControl.START -> if (preparing && unlocked()) {
                service.listenForDemoClicks(true)
                changePhase(RecorderPhase.NATIVE)
                startPanelObservation()
                startNavigation()
            }
            RecorderControl.PAUSE -> if (!preparing && phase != RecorderPhase.PAUSED) {
                panelChecks.flush()
                panelChecks.cancel()
                events.flush()
                flushReturn()
                clearNavigation()
                continuousPrecision = false
                applyCheckpoint()
                proxy.close()
                events.reset()
                generation++
                dragPending = false
                relayEcho = null
                spokenTap = null
                voiceSwipe = null
                startPoint = null
                relayPage = null
                changePhase(RecorderPhase.PAUSED)
                service.listenForDemoClicks(false)
            }
            RecorderControl.RESUME -> if (phase == RecorderPhase.PAUSED && unlocked()) {
                lastStepAt = -1L
                service.listenForDemoClicks(true)
                changePhase(RecorderPhase.NATIVE)
                startPanelObservation()
                startNavigation()
            }
            RecorderControl.PRECISION -> if (recording && unlocked() && !dragPending) {
                panelChecks.flush()
                events.flush()
                if ((demo?.steps?.size ?: 0) >= VoiceShortcut.LIMIT) return FeedbackText.RECORDING_FULL
                flushReturn()
                clearNavigation()
                applyCheckpoint()
                continuousPrecision = true
                if (!armPrecision()) return "精准录制不可用\n已恢复常规录制"
            }
            RecorderControl.CANCEL -> when (phase) {
                RecorderPhase.READY -> finishDemo(true)
                RecorderPhase.ARMED, RecorderPhase.CAPTURING -> leavePrecision()
                else -> Unit
            }
            RecorderControl.FINISH -> finishDemo(true)
        }
        return when (phase) {
            RecorderPhase.PAUSED -> "已暂停"
            RecorderPhase.ARMED, RecorderPhase.CAPTURING -> "精准录制"
            RecorderPhase.RELAYING -> "执行手势"
            RecorderPhase.IDLE -> "请检查步骤"
            RecorderPhase.READY -> "到目标页后开始"
            RecorderPhase.NATIVE -> "正在录制"
        }
    }

    private fun origin(pkg: String) = pkg == homePackage || pkg == service.packageName

    private fun launchEntry(pkg: String): ShortcutStep.OpenApp? {
        if (origin(pkg) || pkg == "com.android.systemui" || pkg == "android") return null
        launchEntries.get(pkg)?.let { return it }
        val entry = runCatching {
            service.getSystemService(LauncherApps::class.java).getActivityList(pkg, android.os.Process.myUserHandle())
                .firstOrNull { it.componentName.packageName == pkg }
        }.getOrNull()
        val component = entry?.componentName ?: service.packageManager.getLaunchIntentForPackage(pkg)?.component ?: return null
        val name = entry?.label ?: runCatching { service.packageManager.getActivityInfo(component, 0)
            .loadLabel(service.packageManager) }.getOrNull() ?: pkg
        return ShortcutStep.OpenApp(component.flattenToString(), name.toString()).also { launchEntries.put(pkg, it) }
    }

    private fun rememberStart(entry: ShortcutStep.OpenApp?) {
        val s = demo ?: return
        val updated = entry?.let(s::rememberStart) ?: return
        if (updated !== s) { demo = updated; store.draft = updated }
    }

    private fun clearNavigation() {
        handler.removeCallbacks(checkForeground)
        navigation.reset()
        returns.reset()
        spokenBackAt = -1L
        handler.removeCallbacks(commitReturn)
        windowRetry?.let(handler::removeCallbacks)
        windowRetry = null
    }

    private fun startNavigation() {
        clearNavigation()
        homePackage = resolveHomePackage()
        recordingFloor = demo?.steps?.size ?: 0
        handler.postDelayed(checkForeground, 500)
        val front = targets.foreground() ?: return
        navigation.enter(front.owner, front.screen, origin(front.owner), false, SystemClock.uptimeMillis())
        rememberStart(launchEntry(front.owner))
    }

    private fun backStep() = ShortcutStep.System(ShortcutStep.SystemAction.BACK,
        navigation.owner.takeUnless { origin(it) || it == "com.android.systemui" }.orEmpty())

    private fun flushReturn() {
        handler.removeCallbacks(commitReturn)
        returns.flush()?.let(::append)
    }

    private fun nativeBack(time: Long) {
        val voiceEcho = spokenBackAt >= 0 && time - spokenBackAt in -40..450
        spokenBackAt = -1L
        val step = backStep()
        val record = returns.acceptClick(time, step.owner)
        flushReturn()
        navigation.acted(navigation.owner, time, back = true)
        if (!voiceEcho && record) append(step)
    }

    private fun opened(entry: ShortcutStep.OpenApp, from: String) {
        events.flush()
        flushReturn()
        val s = demo ?: return
        if (origin(from)) demo = s.beforeOpen(from, recordingFloor)
        rememberStart(entry)
        append(entry)
    }

    private fun observeWindow(front: ShortcutTargets.Foreground, time: Long) {
        val from = navigation.owner
        val isOrigin = origin(front.owner)
        val entry = if (from != front.owner && !isOrigin) launchEntry(front.owner) else null
        val change = navigation.enter(front.owner, front.screen, isOrigin, entry != null, time, front.owner == homePackage)
        if (change.opened && entry != null) opened(entry, from)
        else if (change.home) {
            events.flush()
            flushReturn()
            append(ShortcutStep.System(ShortcutStep.SystemAction.HOME))
        }
        else if (from != front.owner) {
            flushReturn()
            rememberStart(entry)
        }
        if (change.back) {
            flushReturn()
            returns.schedule(time, backStep())
            handler.postDelayed(commitReturn, 180)
        }
    }

    fun windowEvent(e: AccessibilityEvent) {
        targets.windowChanged(e)
        if (!demonstrating || !unlocked()) return
        val page = targets.pageFor(e.windowId)
        val system = SystemPanelLayout.systemOwner(e.packageName?.toString()) || SystemPanelLayout.systemOwner(page?.owner)
        if (phase == RecorderPhase.RELAYING) { if (page != null && !system) relayPage = page; return }
        if (!recording || e.eventTime < nativeSince) return
        if (system || e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED || panels.visible != null) {
            panelWindows.windowHint(e)
            val removed = android.os.Build.VERSION.SDK_INT >= 28 && e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
                e.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_REMOVED != 0
            if (removed && e.windowId == panels.visible?.windowId) observePanel(immediate = true)
            panelChecks.request()
        }
        // A banner or shade must not make the previous app step wait for a transient system window.
        if (e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED && android.os.Build.VERSION.SDK_INT >= 28 &&
            e.windowChanges and (AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or AccessibilityEvent.WINDOWS_CHANGE_FOCUSED) != 0) {
            targets.foreground()?.takeIf { it.owner != navigation.owner &&
                !SystemPanelLayout.systemOwner(it.owner) }?.let { observeWindow(it, e.eventTime) }
        }
        if (system) return
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val owner = e.packageName?.toString() ?: return
            val type = e.className?.toString().orEmpty()
            if (type.contains("PopupWindow") || type.endsWith("Dialog") || type.endsWith("Toast")) return
            events.flush()
            val id = e.windowId
            val time = e.eventTime
            if (page == null || page.windowType == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) {
                windowRetry?.let(handler::removeCallbacks)
                val title = targets.eventTitle(e)
                val front = targets.foreground(id, owner, title)
                if (front != null) observeWindow(front, time)
                else {
                    // The accessibility event can precede publication of the active window.
                    windowRetry = object : Runnable {
                        private var retried = false
                        override fun run() {
                            if (!recording || time < nativeSince || windowRetry !== this) return
                            val latest = targets.foreground(id, owner, title)
                            if (latest != null) observeWindow(latest, time)
                            else if (!retried) { retried = true; handler.postDelayed(this, 220) }
                        }
                    }.also { handler.postDelayed(it, 80) }
                }
            }
        }
        if (page != null && page.owner != service.packageName && !returns.waiting) scheduleCheckpoint(page)
    }

    private fun scheduleCheckpoint(p: StepPage) {
        val step = demo?.steps?.lastOrNull() ?: return
        val launch = step.action() as? ShortcutStep.OpenApp
        if (launch != null && launch.component.substringBefore('/') != p.owner) return
        if ((step.action() as? ShortcutStep.System)?.action == ShortcutStep.SystemAction.HOME && p.owner != homePackage) return
        if (SystemClock.uptimeMillis()-lastStepAt !in 0..2500) return
        if ((step.action() as? ShortcutStep.Captured)?.data?.target?.page == p) return
        pendingPage = p
        pendingAction = step
        handler.removeCallbacks(confirmPage)
        handler.postDelayed(confirmPage,220)
    }

    private fun applyCheckpoint() {
        val p = pendingPage ?: return
        val step = pendingAction
        pendingPage = null
        pendingAction = null
        handler.removeCallbacks(confirmPage)
        val s = demo ?: return
        if (step != null && step === s.steps.lastOrNull() && targets.visible(p)) {
            val next = s.copy(steps = s.steps.dropLast(1)+ShortcutStep.Checked(step.action(),p))
            demo = next
            store.draft = next
        }
    }

    private fun leavePrecision() {
        continuousPrecision = false
        proxy.close()
        changePhase(RecorderPhase.NATIVE)
        // Everything visible at handover happened in precise mode and already owns its step.
        panels.observe(panelWindows.read(), SystemClock.uptimeMillis(), immediate = true)
        panelChecks.request()
        startNavigation()
    }

    private fun armPrecision(): Boolean {
        if (proxy.arm()) { changePhase(RecorderPhase.ARMED); return true }
        leavePrecision()
        return false
    }

    private fun proxyEnded(step: RecordedAction?, message: String?) {
        if (!demonstrating) return
        val spoken = spokenRelayStep
        spokenRelayStep = null
        spokenRelay = false
        changePhase(RecorderPhase.NATIVE)
        if (step != null) {
            relayEcho = GestureEcho(step, relayWindowStart, SystemClock.uptimeMillis())
            claimEdgePull(step)
            appendCaptured(step)
        } else if (message == null && spoken != null) append(spoken)
        if (step != null || spoken != null && message == null) relayPage?.let(::scheduleCheckpoint)
        relayPage = null
        val next = precisionAfterStroke(continuousPrecision, afterRelay, demo?.steps?.size ?: 0)
        afterRelay = null
        when (next) {
            RecorderControl.PRECISION -> if (!armPrecision()) VoiceControlService.updateBar("常规录制")
            RecorderControl.PAUSE, RecorderControl.FINISH -> control(next)
            else -> leavePrecision()
        }
        if (message != null) VoiceControlService.updateBar(message)
    }

    fun nativeEvent(e: AccessibilityEvent) {
        if (!recording || dragPending || e.eventTime < nativeSince ||
            e.packageName?.toString() == service.packageName || !unlocked()) return
        val owner = e.packageName?.toString() ?: return
        val system = SystemPanelLayout.systemOwner(owner)
        if (system && (e.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED || e.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED))
            panelChecks.flush()
        if (owner != navigation.owner && !system) {
            val front = targets.foreground(e.windowId, owner)
            if (front != null) observeWindow(front, e.eventTime)
            else if (origin(owner)) return  // A detached launcher icon can deliver its click after the app opens.
        }
        events.accept(e, service.shortcutScreenSize()) { target, type, time, dx, dy ->
            if (type == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
                if (system && SystemPanelLayout.shadeScroller(target.id.substringAfterLast('/'), target.kind) &&
                    panels.openingScroll(e.windowId, time)) {
                    panelChecks.request()
                    return@accept true
                }
                val echo = relayEcho?.scroll(target, time, dx, dy) == true
                val voice = voiceSwipe
                if (!echo && voice != null && time in voice.started..(voice.started + 800) &&
                    voice.step.owner == target.page.owner && voice.step.command == RecordedAction.scrollCommand(dx, dy)) {
                    if (voice.target == null) voice.target = target
                }
                if (!echo) { flushReturn(); navigation.acted(target.page.owner, time) }
                echo
            } else {
                val (w, h) = service.shortcutScreenSize()
                val tap = spokenTap
                val box = target.box
                val inside = tap != null && tap.x.toDouble() / w in box.left..box.right && tap.y.toDouble() / h in box.top..box.bottom
                val voice = target.page.owner == receiptOwner && tap?.isReceipt(time, inside, target.text) == true
                if (voice) spokenTap = null
                val back = type == AccessibilityEvent.TYPE_VIEW_CLICKED && RecordedBack.described(target.desc)
                val inferred = back && !returns.acceptClick(time, target.page.owner)
                val suppressed = voice || inferred || relayEcho?.click(target, time) == true
                if (!suppressed) {
                    flushReturn()
                    navigation.acted(target.page.owner, time, back)
                }
                suppressed
            }
        }
    }

    fun systemDispatched(command: String) {
        if (!acceptsVoiceSteps) return
        val action = ShortcutStep.SystemAction.values().firstOrNull { it.command == command }
        if (action == null && command !in ShortcutStep.swipeNames) return
        events.flush()
        val time = SystemClock.uptimeMillis()
        val back = action == ShortcutStep.SystemAction.BACK
        if (action == ShortcutStep.SystemAction.HOME) homePackage?.let { navigation.launched(it, time) }
        val record = !back || returns.acceptClick(time, backStep().owner)
        flushReturn()
        navigation.acted(navigation.owner, time, back)
        if (!record) return
        if (back) spokenBackAt = time
        if (action == null) {
            currentOwner()?.let {
                val fallback = ShortcutStep.Swipe(command, it)
                append(fallback)
                voiceSwipe = VoiceSwipe(fallback, SystemClock.uptimeMillis())
            }
            return
        }

        if (action == ShortcutStep.SystemAction.NOTIFICATIONS || action == ShortcutStep.SystemAction.CONTROLS) {
            panels.alreadyRecorded(action, time)
            if (recording) panelChecks.request()
        }
        append(if (action == ShortcutStep.SystemAction.BACK) backStep() else ShortcutStep.System(action))
    }

    private fun startPanelObservation() {
        panelChecks.cancel()
        panelWindows.clearHint()
        val scene = panelWindows.read()
        panels.start(scene)
        if (scene === PanelScene.Unknown) panelChecks.request()
    }

    fun panelContentChanged(event: AccessibilityEvent) {
        if (!recording || event.eventTime < nativeSince || !SystemPanelLayout.systemOwner(event.packageName?.toString())) return
        panelWindows.windowHint(event)
        panelChecks.request()
    }

    private fun observePanel(immediate: Boolean = false) {
        if (!recording || inPrecision || dragPending || !unlocked()) return
        val action = panels.observe(panelWindows.read(), SystemClock.uptimeMillis(), immediate)
        if (panels.confirming) panelChecks.confirm()
        if (action == null) return
        events.flush()
        flushReturn()
        append(ShortcutStep.System(action))
    }

    private fun claimEdgePull(step: RecordedAction) {
        if (step.kind != RecordedKind.GESTURE) return
        val from = step.path.first()
        val to = step.path.last()
        val h = service.shortcutScreenSize().second
        val edge = (40 * service.resources.displayMetrics.density).roundToInt()
        val slop = android.view.ViewConfiguration.get(service).scaledTouchSlop
        if (SystemPanelLayout.possibleEdgePull(from, to, h, edge, slop))
            panels.alreadyRecorded(null, SystemClock.uptimeMillis())
    }

    private fun appendCaptured(action: RecordedAction) {
        val t = action.target
        if (demo?.let { it.autoStart && it.component.isEmpty() && it.steps.isEmpty() } == true)
            rememberStart(launchEntry(t.page.owner))
        val voice = voiceSwipe
        val s = demo ?: return
        val last = s.steps.lastOrNull()
        if (action.kind == RecordedKind.SCROLL && voice != null && last?.action() === voice.step &&
            voice.target?.sameControl(t) == true && voice.step.command == RecordedAction.scrollCommand(action.dx, action.dy)) {
            val measured = ShortcutStep.Captured(action)
            val replacement = if (last is ShortcutStep.Checked) last.copy(action = measured) else measured
            val updated = s.copy(steps = s.steps.dropLast(1) + replacement)
            if (pendingAction === last) pendingAction = replacement
            demo = updated
            store.draft = updated
            voiceSwipe = null
            refreshCapsule()
            return
        }
        append(ShortcutStep.Captured(action))
    }

    private fun append(step: ShortcutStep) {
        applyCheckpoint()
        val s = demo ?: return
        if (!acceptsVoiceSteps) return
        if (spokenRelay) { spokenRelayStep = step; return }
        if (s.steps.size >= VoiceShortcut.LIMIT) {
            VoiceControlService.updateBar(FeedbackText.RECORDING_FULL)
            return
        }
        val updated = s.copy(steps = s.steps + step)
        demo = updated
        store.draft = updated
        lastStepAt = SystemClock.uptimeMillis()
        voiceSwipe = null
        refreshCapsule()
    }

    fun launched(component: ComponentName, name: String) {
        if (!acceptsVoiceSteps) return
        val entry = ShortcutStep.OpenApp(component.flattenToString(), name)
        navigation.launched(component.packageName, SystemClock.uptimeMillis())
        opened(entry, navigation.owner)
    }

    fun describePoint(x: Int, y: Int): ShortcutStep? {
        val target = targets.at(x, y) ?: return null
        val (w, h) = service.shortcutScreenSize()
        if (x !in 0 until w || y !in 0 until h || w < 2 || h < 2) return null
        val point = TracePoint(x.toDouble() / (w - 1), y.toDouble() / (h - 1), 0)
        return ShortcutStep.Captured(RecordedAction(RecordedKind.TAP, target, listOf(point)))
    }

    fun numberTapped(step: ShortcutStep, x: Int, y: Int) {
        if (!acceptsVoiceSteps) return
        events.flush()
        val captured = step as? ShortcutStep.Captured ?: return
        flushReturn()
        navigation.acted(captured.data.target.page.owner, SystemClock.uptimeMillis())
        receiptOwner = captured.data.target.page.owner
        spokenTap = DemonstratedTap(captured.data.target.text,x,y,SystemClock.uptimeMillis())
        appendCaptured(captured.data)
    }

    fun markDrag(end: Boolean): String {
        val s = demo ?: return "请先开始示范"
        if (!recording || dragPending) return "请先继续录制"
        val point = service.shortcutGridPoint() ?: return "请用网格定位"
        val target = targets.at(point.first, point.second) ?: return "此处无法录制"
        if (!end) {
            startPoint = point
            startTarget = target
            startWindow = service.shortcutWindowAt(point.first, point.second)?.id
            VoiceControlService.showGrid()
            return "已记录起点\n请选择拖动终点"
        }
        val start = startPoint ?: return "请先说「拖动起点」"
        val original = startTarget ?: return "请重新选择拖动起点"
        val current = targets.at(start.first, start.second)
        if (current == null || !original.sameControl(current) || !original.labelsAgree(current) ||
            service.shortcutWindowAt(start.first, start.second)?.id != startWindow || !unlocked()) return "请重新选择拖动起点"
        events.flush()
        if (s.steps.size >= VoiceShortcut.LIMIT) return FeedbackText.RECORDING_FULL
        startPoint = null
        startTarget = null
        VoiceControlService.hideGrid()
        val (w, h) = service.shortcutScreenSize()
        if (w < 2 || h < 2) return "页面未就绪"
        fun normalized(p: Pair<Int, Int>, time: Long) = TracePoint(
            (p.first.toDouble() / (w - 1)).coerceIn(0.0, 1.0), (p.second.toDouble() / (h - 1)).coerceIn(0.0, 1.0), time)
        val duration = if (start == point) 60L else 520L
        val step = RecordedAction(RecordedKind.GESTURE, original,
            listOf(normalized(start, 0), normalized(point, duration)), endpoint = target)
        val started = SystemClock.uptimeMillis()
        val token = generation
        dragPending = true
        val accepted = send(start, point, duration) { ok ->
            if (generation == token) {
                dragPending = false
                if (recording && ok) {
                    relayEcho = GestureEcho(step, started, SystemClock.uptimeMillis())
                    claimEdgePull(step)
                    appendCaptured(step)
                }
            }
        }
        if (!accepted) dragPending = false
        return if (accepted) "正在示范手势" else "手势未执行"
    }

    fun dispatchSpoken(gesture: GestureDescription, callback: AccessibilityService.GestureResultCallback? = null): Boolean {
        if (phase == RecorderPhase.CAPTURING || phase == RecorderPhase.RELAYING) return false
        if (phase == RecorderPhase.ARMED) {
            spokenRelay = true
            return proxy.spoken(gesture).also { if (!it) spokenRelay = false }
        }
        return runCatching { service.dispatchGesture(gesture, callback, handler) }.getOrDefault(false)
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

    private fun replayCaptured(a: RecordedAction, hit: ShortcutTargets.Hit, live: () -> Boolean,
                               done: (Boolean) -> Unit): Boolean {
        val point = hit.x to hit.y
        val (w,h) = service.shortcutScreenSize()
        return when (a.kind) {
            RecordedKind.INPUT -> targets.edit(a).also { if (it) done(true) }
            RecordedKind.TAP, RecordedKind.LONG_PRESS -> {
                if (targets.click(a)) {
                    done(true)
                    true
                } else {
                    val current = targets.locate(a) ?: return false
                    if (current != hit) return false
                    send(point, point, if (a.kind == RecordedKind.LONG_PRESS)
                        android.view.ViewConfiguration.getLongPressTimeout() + 100L else 60L, done)
                }
            }
            RecordedKind.SCROLL -> {
                val count = a.scrollStrokes()
                if (count <= 0) return false
                fun swipe(index: Int, current: ShortcutTargets.Hit): Boolean {
                    if (!live()) return false
                    val rect = current.bounds
                    val halfX = a.dx / count * rect.width() / 2
                    val halfY = a.dy / count * rect.height() / 2
                    val from = (current.x + halfX).roundToInt() to (current.y + halfY).roundToInt()
                    val to = (current.x - halfX).roundToInt() to (current.y - halfY).roundToInt()
                    if (from == to || service.shortcutWindowAt(from.first, from.second)?.id != current.windowId ||
                        service.shortcutWindowAt(to.first, to.second)?.id != current.windowId) return false
                    return send(from, to, 430L) { ok ->
                        if (!ok || !live()) done(false)
                        else if (index + 1 == count) done(true)
                        else handler.postDelayed({
                            val next = if (live()) targets.locate(a) else null
                            if (next == null || !swipe(index + 1, next)) done(false)
                        }, 220L)
                    }
                }
                swipe(0, hit)
            }
            RecordedKind.GESTURE -> {
                // A thumb or percentage label can move as soon as the slider is used.
                // A range drag stays in the original window and uses just its start anchor.
                val end = if (a.target.range) hit else a.endpoint?.let { t ->
                    if (t.sameControl(a.target) && t.labelsAgree(a.target)) hit
                    else targets.locate(a.copy(target = t), a.path.last()) ?: return false
                }
                fun normalized(rect: android.graphics.Rect): FractionBox? {
                    val clipped = android.graphics.Rect(rect)
                    if (!clipped.intersect(0, 0, w, h)) return null
                    return FractionBox(clipped.left.toDouble()/w, clipped.top.toDouble()/h,
                        clipped.right.toDouble()/w, clipped.bottom.toDouble()/h)
                }
                val startBox = normalized(hit.bounds) ?: return false
                val endBox = end?.let { normalized(it.bounds) ?: return false }
                val mapped = a.retargetPath(startBox, endBox) ?: return false
                fun windowAt(p: TracePoint) = service.shortcutWindowAt((p.x*(w-1)).roundToInt(), (p.y*(h-1)).roundToInt())?.id
                if (windowAt(mapped.first()) != hit.windowId || end != null && windowAt(mapped.last()) != end.windowId) return false
                gestures.send(mapped, live, done, range = a.target.range)
            }
        }
    }

    fun play(s: VoiceShortcut, alive: () -> Boolean, allowAction: () -> Boolean, delayForSlot: () -> Long): String {
        stop()
        if (delayForSlot() > 0) return "请稍后再试"
        val launchFirst = s.needsInitialLaunch(currentOwner())
        if (!unlocked() || !alive() || (launchFirst && (!allowAction() || !launch(s)))) return "无法启动「${s.app}」"
        if (s.steps.isEmpty()) return "已打开「${s.app}」"
        val navigator by lazy { LabNavigator(service) }
        val token = generation
        var index = 0
        var waitPage: StepPage? = null
        var gate = ShortcutStepGate(SystemClock.elapsedRealtime())
        fun finish(message: String) {
            stop()
            VoiceControlService.updateBar(message)
            SessionState.lastMatch = message
        }
        val tick = object : Runnable {
            override fun run() {
                if (generation != token || !alive() || !unlocked()) { if (generation == token) stop(); return }
                waitPage?.let { page ->
                    val ready = if (targets.visible(page)) 0 to 0 else null
                    when (gate.observe(ready,SystemClock.elapsedRealtime())) {
                        ShortcutStepGate.Decision.TIMEOUT -> { finish("第 ${index} 步等候超时"); return }
                        ShortcutStepGate.Decision.READY -> { waitPage = null; gate = ShortcutStepGate(SystemClock.elapsedRealtime()) }
                        else -> { handler.postDelayed(this,250); return }
                    }
                }
                if (index >= s.steps.size) { finish("已完成「${s.name}」"); return }
                val step = s.steps[index].action()
                val captured = (step as? ShortcutStep.Captured)?.data
                val hit = captured?.let(targets::locate)
                val active = currentOwner()
                val system = step as? ShortcutStep.System
                val expected = step.ownerOr(pkg(s))
                val awaitingStart = launchFirst && index == 0 && pkg(s)?.let { it != active } == true
                val here = !awaitingStart && (captured != null || step is ShortcutStep.OpenApp || step is ShortcutStep.PullShade ||
                    (system != null && expected == null) || (expected != null && active == expected))
                // 2026-12-20 助手保存的步骤始终重新查找本页唯一导航按钮，禁止退回普通文字或坐标点击。
                val navigationTap = (step as? ShortcutStep.Tap)?.takeIf { it.navigation }
                val screen = if (here && navigationTap != null) navigator.snapshot() else null
                val named = screen?.let { navigationTap?.navigationTarget(it) }
                // 启动和切页时控件可能还没有出现，交给原有 15 秒门限等待，不重置计时。
                if (navigationTap != null && !awaitingStart &&
                    (active != null && active != navigationTap.owner ||
                        screen != null && (screen.packageName != navigationTap.owner ||
                            screen.targets.count { it.label == navigationTap.label } > 1))) {
                    finish("已停在第 ${index + 1} 步（${step.title()}）")
                    return
                }
                val target = if (!here) null else when (step) {
                    is ShortcutStep.Captured -> hit?.let { it.x to it.y }
                    is ShortcutStep.Checked -> null
                    is ShortcutStep.System, is ShortcutStep.OpenApp, is ShortcutStep.Swipe -> 0 to 0
                    is ShortcutStep.PullShade -> service.shortcutScreenSize().let { (if (step.right) it.first * 3 / 4 else it.first / 4) to 1 }
                    is ShortcutStep.ButtonAt -> service.shortcutButtonPoint(step)
                    is ShortcutStep.Tap -> if (step.navigation) named?.let { it.x to it.y }
                        else service.shortcutTextPoint(step.label)
                    is ShortcutStep.Drag -> if (service.shortcutScreenSize() == (step.width to step.height) &&
                        service.shortcutAnchor(step.x, step.y) == step.anchor) step.x to step.y else null
                }
                when (gate.observe(target, SystemClock.elapsedRealtime(), screen)) {
                    ShortcutStepGate.Decision.TIMEOUT -> { finish("已停在第 ${index + 1} 步（${step.title()}）"); return }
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
                val gestureTime = if (captured?.kind == RecordedKind.SCROLL) captured.scrollStrokes() * 650L
                    else captured?.path?.lastOrNull()?.ms ?: 0L
                handler.postDelayed(this,maxOf(gate.delayForCompletion(SystemClock.elapsedRealtime()),gestureTime+2500L))
                fun advance(completed: Boolean) {
                    if (generation != token) return
                    handler.removeCallbacks(this)
                    if (!completed) { finish("第 ${index + 1} 步被中断"); return }
                    service.shortcutGestureFinished()
                    waitPage = (s.steps[index] as? ShortcutStep.Checked)?.after
                    index++
                    if (index == s.steps.size && waitPage == null) { finish("已完成「${s.name}」"); return }
                    gate = ShortcutStepGate(SystemClock.elapsedRealtime())
                    handler.postDelayed(this, 350L)
                }
                val ok = when {
                    navigationTap != null -> (screen != null && named != null && navigator.click(screen, named.id))
                        .also { if (it) advance(true) }
                    captured != null && hit != null -> replayCaptured(captured,hit,{ token == generation && alive() && unlocked() },::advance)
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

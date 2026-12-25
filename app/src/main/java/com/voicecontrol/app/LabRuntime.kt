package com.voicecontrol.app

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** 对话只在本次助手会话中保留。每句话最多启动一个任务，空闲时不截图、不联网。 */
internal class LabRuntime(
    private val context: Context,
    private val ready: () -> Boolean,
    private val ordinary: () -> Boolean,
    private val allowAction: () -> Boolean,
    private val extend: () -> Unit,
    private val actionDelay: () -> Long = { 0L },
    private val perform: (LabTools.Call) -> Boolean
) {
    companion object {
        private val revision = AtomicLong()
        fun settingsChanged() {
            revision.incrementAndGet()
            val running = LabAssistantSession.current ?: return
            if (Looper.getMainLooper() == Looper.myLooper()) running.revoke()
            else running.handler.post { running.revoke() }
        }
        private val worker by lazy { Executors.newFixedThreadPool(2) { r ->
            Thread(r,"LabRequest").apply { isDaemon = true }
        } }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val lock = context.getSystemService(KeyguardManager::class.java)
    private fun safe() = runCatching {
        ready() && audio.mode == AudioManager.MODE_NORMAL && power.isInteractive && !lock.isKeyguardLocked
    }.getOrDefault(false)
    private var version = revision.get()
    @Volatile private var task: LabJob? = null
    private var question = false
    private var requestedWindow: Pair<String,Int>? = null
    private var requestedLive = false
    private var questionPage: Any? = null
    private var route: VoiceShortcut? = null
    private val skills = LabSkills(context)
    private data class Origin(val page: Any?, val focus: Long, val labels: NumberReviewContext.Snapshot?,
                              val grid: VoiceGrid.Page?) {
        fun current(service: VoiceControlService, call: LabTools.Call) =
            page != null && page === VoiceControlService.motionPage() && service.labFocusEpoch == focus &&
                (call.action !in LabTools.labelActions || labels != null &&
                    labels == VoiceControlService.numberReviewSnapshot() && call.arg.toInt() in 1..labels.targets.size) &&
                grid === VoiceControlService.gridSnapshot()
    }
    private fun origin(service: VoiceControlService,page: Any?) = Origin(page,service.labFocusEpoch,
        VoiceControlService.numberReviewSnapshot(),VoiceControlService.gridSnapshot())
    private data class Pending(val call: LabTools.Call,val user: String,val origin: Origin,val until: Long)
    private var pending: Pending? = null
    private var skillPlaying = false
    fun observed(action: String) {
        if (entered && action in LabTools.commands) skills.observed(LabTools.label(action),LabTools.Call(action))
    }
    val entered get() = LabAssistantSession.current === this
    val waitingForGoal get() = question
    val awaitingChoice get() = (task as? LabTask)?.awaitingReply == true
    private val busy get() = task != null || question || pending != null
    private fun show(text: String) { VoiceControlService.assistantMessage(text) }
    private fun revoke() {
        val active = entered
        cancel()
        if (active) show("已停止联网操作")
    }
    private fun permitted() = entered && revision.get() == version && ordinary() && safe()
    private var timeout: Runnable? = null
    private fun limit(ms: Long, action: () -> Unit) {
        timeout?.let(handler::removeCallbacks)
        timeout = Runnable(action).also { handler.postDelayed(it,ms) }
    }
    private fun clearTask() {
        pending = null
        if (skillPlaying) {
            skillPlaying = false
            VoiceControlService.shortcuts?.takeIf { it.playing }?.stop()
        }
        handler.removeCallbacksAndMessages(null)
        timeout = null
        task?.cancel()
        task = null
        question = false
        requestedWindow = null
        requestedLive = false
        questionPage = null
        route = null
    }

    fun yieldToLocal() {
        if (!entered) return
        clearTask()
        skills.reset()
    }

    fun cancel() {
        clearTask()
        skills.endSession()
        visualPage = null
        visualWindow = null
        conversation.clear()
        LabAssistantSession.detach(this)
    }

    fun leave() {
        cancel()
        show("已回到普通聆听")
    }

    fun enter(): Boolean {
        if (!safe() || !ordinary()) { show("请在普通聆听时使用"); return false }
        if (!LabSettings.aiEnabled(context)) { show("请先开启「AI 操作」"); return false }
        version = revision.get()
        LabAssistantSession.attach(this)
        return true
    }

    // 先暂停即将派发的动作，听清后再决定取消、换目标或继续。尾音与新任务隔离。
    private val conversation = LabConversation()
    private var visualPage: Any? = null
    private var visualWindow: Pair<String,Int>? = null
    private val interruption = LabInterruption()
    val navigating get() = task != null
    fun speechStarted() {
        val running = task ?: return
        if (running is LabTask && running.awaitingReply) return
        val now = SystemClock.elapsedRealtime()
        interruption.mark(now)
        running.speech.start(now)
    }
    fun speechOngoing() {
        // 每个新任务的计时器从零开始，尾音无法再次把它置为暂停。
        task?.speech?.extend(SystemClock.elapsedRealtime())
    }

    fun recheck() {
        if (!entered) return
        if (!safe() || revision.get() != version) revoke()
        else if (!ordinary() && (busy || route != null)) clearTask()
    }

    private fun reply(user: String, message: String, visual: Boolean = false) {
        if (!permitted()) return
        visualPage = if (visual) VoiceControlService.motionPage() else null
        conversation.remember(user,message.substringBefore('\n'),visual)
        show(message)
    }

    fun heard(raw: String, request: LabPolicy.Request?, heardPage: Any?, ordinaryCommand: Boolean = false,
              heardFocus: Long? = null, direct: String? = null, local: (String) -> Unit = {}): Boolean {
        val text = LabPolicy.clean(raw)
        val explicit = LabPolicy.request(raw)
        if (!entered && (explicit == null || !enter())) return explicit != null
        if (!permitted()) { revoke(); return true }
        val value = explicit?.goal ?: text
        if (value == "继续") {
            extend()
            return true
        }
        if (interruption.consume(value,SystemClock.elapsedRealtime()) || LabPolicy.stop(value)) {
            val working = busy
            clearTask()
            skills.reset()
            show(if (working) "已停止操作\n仍在聆听" else "正在聆听")
            return true
        }
        if (value.isBlank()) {
            if (explicit != null) show("小助手正在聆听")
            return true
        }
        val password = LabConversation.password(raw)
        if (password != null) {
            clearTask()
            skills.reset()
            conversation.clear()
            val service = VoiceControlService.labService()
            if (service == null || heardPage == null || heardPage !== VoiceControlService.motionPage() ||
                heardFocus == null || service.labFocusEpoch != heardFocus) show("请先选中密码框")
            else if (!allowAction()) show("请稍后再试")
            else show(service.localPasswordAction(password,heardFocus))
            return true
        }
        val navigation = task as? LabTask
        if (navigation?.awaitingReply == true && explicit == null && navigation.answer(text,heardPage)) return true
        val proposed = pending
        if (value in setOf("确认执行","确定执行")) {
            clearTask()
            if (proposed == null || proposed.until < SystemClock.elapsedRealtime() ||
                heardPage !== proposed.origin.page || raw.any { it == '?' || it == '？' }) show("没有待确认的操作")
            else execute(proposed.user,proposed.call,proposed.origin)
            return true
        }
        pending = null
        val asked = if (raw.any { it == '?' || it == '？' }) "$value？" else value
        val teach = LabMemory.teaching(asked)
        if (teach != null) {
            val routeToKeep = route
            clearTask()
            val service = VoiceControlService.labService()
            if (teach is LabMemory.Companion.Teaching.Alias && service != null &&
                LabMemory.allowedPhrase(teach.phrase) && LabTools.offer(teach.target) &&
                LabMemory.allowedPhrase(teach.target) && skills.taught(teach) == null) {
                learn(service,teach)
            } else show(skills.teach(teach,routeToKeep))
            return true
        }
        // 控制中心不是普通应用窗口。用用户原话匹配，不让聊天回复或网页内容启动系统动作。
        if (!ordinaryCommand && direct == null && !question) {
            val action = skills.local(asked)
            val service = VoiceControlService.labService()
            if (action != null && service != null) {
                clearTask()
                skills.reset()
                execute(asked,action,origin(service,heardPage))
                return true
            }
        }
        val parsed = LabPanel.request(asked)
        val panel = if (parsed != null && parsed.enable && !parsed.open && parsed.target != LabPanel.RECORD)
            parsed.copy(open = true) else parsed
        if (panel != null && startPanel(panel,heardPage,asked)) return true
        if (direct != null) {
            if (heardPage == null || heardPage !== VoiceControlService.motionPage()) {
                yieldToLocal()
                show("页面已切换\n请重新说出口令")
                return true
            }
            if (navigation?.acceptsLocalHelp(direct) != true) yieldToLocal()
            local(direct)
            return false
        }
        if (ordinaryCommand && explicit == null) {
            if (navigation?.acceptsLocalHelp(text) != true) yieldToLocal()
            return false
        }
        if (task != null && LabConversation.progressQuery(value)) {
            show(when (task) {
                is LabTask -> if (awaitingChoice) "我在等你选择下一步" else "我在帮你查找页面入口"
                is LabScreenAnswer -> "正在识别当前页面"
                is LabScreenTask -> "我在核对画面和下一步操作"
                is LabPanelTask -> "我在查看控制中心"
                else -> "我在想怎么回答你"
            })
            return true
        }
        // 单个杂音不应该取消正在执行的步骤。明确选项已在上面优先处理。
        if (busy && explicit == null && text.length <= 1) return true
        val routeToSave = route
        if (routeToSave != null && (text == "保存这条路线" || text.startsWith("保存为"))) {
            clearTask()
            val name = if (text.startsWith("保存为")) text.drop(3) else routeToSave.name
            val error = ShortcutStore(context).saveNavigation(routeToSave.copy(name = name))
            show(error ?: "已保存\n可说「执行$name」")
            return true
        }
        val goal = (request?.goal ?: value).let {
            if (raw.any { c -> c == '？' || c == '?' } && '？' !in it && '?' !in it) "$it？" else it
        }
        if (question && explicit == null) {
            val bound = requestedWindow
            val realtime = requestedLive
            val same = heardPage != null && questionPage === heardPage && heardPage === VoiceControlService.motionPage()
            clearTask()
            if (!same || bound == null) show("页面已切换\n请重新说出口令")
            else startScreen(goal,bound,realtime)
            return true
        }
        clearTask()
        skills.reset()
        startAi(goal,heardPage)
        return true
    }

    private fun startPanel(request: LabPanel.Request, heardPage: Any?, phrase: String): Boolean {
        val service = VoiceControlService.labService() ?: return false
        val window = LabPanelTask.current(service)
        if (!request.open && window == null) return false
        clearTask()
        skills.reset()
        if (heardPage == null || heardPage !== VoiceControlService.motionPage()) {
            show("页面已切换\n请重新说出口令")
            return true
        }
        // 面板名称和结果留在本机。不要把附件面板或旧图作为下一次看屏的指代。
        conversation.pageChanged()
        visualPage = null
        visualWindow = null
        val job = LabPanelTask(service,request,window,::permitted,allowAction,actionDelay) { message ->
            val sent = (task as? LabPanelTask)?.dispatched == true
            task = null
            if (permitted()) {
                if (sent) {
                    val call = when (request.target) {
                        LabPanel.RECORD -> LabTools.Call("screen_record")
                        null -> LabTools.Call("show_quick_settings")
                        else -> LabTools.Call("panel",request.target)
                    }
                    skills.observed(phrase,call)
                }
                show(message)
            }
        }
        task = job
        job.start()
        return true
    }

    private fun startAi(goal: String, heardPage: Any?) {
        val service = VoiceControlService.labService() ?: return show("请先开启无障碍服务")
        if (visualPage != null && (visualPage !== heardPage || visualWindow != LabViewFrame.activeWindow(service,readOnly = true))) {
            conversation.pageChanged()
            visualPage = null
            visualWindow = null
        }
        val prefix = LabVisual.screenPrefix(goal)?.takeIf { LabConversation.screenAllowed(goal) }
        val mode = conversation.mode(goal)
        if (mode == LabConversation.Mode.BLOCK) return show("内容无法发送\n请换一种说法")
        if (prefix == null && mode == LabConversation.Mode.CHAT) {
            startChat(service,goal,heardPage)
            return
        }
        if (heardPage == null || heardPage !== VoiceControlService.motionPage()) return show("页面已切换\n请重新说出口令")
        if (prefix == null && mode == LabConversation.Mode.NAVIGATE) {
            navigate(service,goal,goal)
            return
        }
        val action = if (prefix != null) goal.drop(prefix.length) else goal
        val realtime = prefix == LabVisual.REALTIME
        val readOnly = !realtime && (mode == LabConversation.Mode.READ || prefix != null &&
            (LabConversation.quickLook(action) || LabConversation.asking(action) || LabScreenAnswer.matches(action)))
        val bound = LabViewFrame.activeWindow(service,readOnly)
        if (bound == null || !LabSettings.screenEnabled(context)) {
            if (readOnly) describeMenu(service,goal)
            else show(if (!LabSettings.supportsScreen) "看屏需要 Android 14" else "这页不支持看屏操作")
            return
        }
        if (LabPolicy.clean(action).isEmpty()) {
            question = true
            requestedLive = realtime
            questionPage = heardPage
            requestedWindow = bound
            VoiceControlService.assistantMessage(if (realtime) "请说要持续做什么" else "请说出问题或操作要求",question = true)
            limit(12_000) { clearTask(); show("可随时继续提问或操作") }
        } else startScreen(action,bound,realtime,readOnly)
    }

    // 「以后我说 X 就 Y」只解释 Y 的意图，绝不在教学过程中执行它。
    private fun learn(service: VoiceControlService, command: LabMemory.Companion.Teaching.Alias) {
        skills.reset()
        val goal = command.target
        val tools = skills.context(goal,null,null)
        val job = LabChatTask(service,goal,emptyList(),worker,::permitted,tools) { answer ->
            task = null
            if (!permitted()) return@LabChatTask
            val call = when (val result = answer.plan) {
                is LabDialogue.Reply.Action -> result.call
                is LabDialogue.Reply.Navigate -> LabTools.Call("navigate",result.goal.removePrefix("打开"))
                else -> null
            }
            if (call != null && LabMemory.reusable(call) && LabTools.gate(goal,call) == LabTools.Gate.RUN &&
                (call.action != "shortcut" || call.arg in tools.skills)) {
                val item = LabMemory.Item(command.phrase,call)
                show(skills.save(item,explain = true))
            } else show(answer.error ?: "请先完成操作\n再说「记住这个操作叫"+command.phrase+"」")
        }
        task = job
        job.start()
    }

    private fun propose(user: String, call: LabTools.Call, from: Origin, tools: LabTools.Context) {
        val proposed = when (call.action) {
            "learned" -> if (call.arg in tools.learned) skills.learned(call.arg) else null
            "shortcut" -> call.takeIf { it.arg in tools.skills && ShortcutStore(context).get(it.arg) != null }
            else -> call
        } ?: return show("未找到对应操作\n请说出完整名称")
        // 只允许借用这次实际给出的候选，不能凭空调用本机的其他快捷操作。
        val gate = LabTools.gate(user,call)
        when {
            gate == LabTools.Gate.REJECT -> show("操作要求不明确\n请重新说明")
            gate == LabTools.Gate.CONFIRM || proposed.action in LabTools.needsConfirmation -> {
                pending = Pending(proposed,user,from,SystemClock.elapsedRealtime()+15_000L)
                limit(15_000L) { pending = null }
                VoiceControlService.assistantMessage(proposed.title+"？说「确认执行」或「取消」",question = true)
            }
            else -> execute(user,proposed,from)
        }
    }

    // 直接交给类型明确的本机执行器。不要把模型的任意字符串当成第二条语音重新识别。
    private fun execute(user: String, call: LabTools.Call, from: Origin) {
        val service = VoiceControlService.labService() ?: return show("无障碍已断开")
        if (!permitted() || !LabSettings.aiEnabled(context) || !LabTools.valid(call)) return
        if (!from.current(service,call)) return show("页面或目标已变化（未执行）")
        val (id,arg) = call
        if (from.grid != null && id !in LabTools.gridActions) return show("请先退出网格")
        when (id) {
            "leave" -> leave()
            "screen_record","panel" -> {
                val target = if (id == "screen_record") LabPanel.RECORD else LabPanel.name(arg) ?: return show("未识别开关名称")
                startPanel(LabPanel.Request(true,target,enable=true),from.page,user)
            }
            "navigate" -> navigate(service,"打开"+arg,user)
            "visual","screen" -> {
                val read = id == "screen"
                if (read && !conversation.canRead(user)) return show("请说「看屏幕」查看当前页面")
                val bound = LabViewFrame.activeWindow(service,read) ?: return show("暂时无法识别当前页面")
                startScreen(user,bound,false,read)
            }
            else -> {
                if (actionDelay() > 0L) return show("操作过于频繁\n请稍后重试")
                if (id in LabTools.edits && service.labEditor() == null) return show("请先选中普通输入框")
                if (id in LabTools.edits || id in LabTools.labelActions || id == "tap_text" || id == "hold_text") {
                    if (service.labChatInput() != LabChatInput.CLEAR) return show("页面已变化（未执行）")
                }
                val before = resultValue(id)
                val sent = runCatching { perform(call) }.getOrDefault(false)
                if (id == "shortcut") skillPlaying = sent
                if (id == "exit_session" || id == "dictate" || id == "repeat" || id == "shortcut") return
                if (sent) {
                    skills.observed(user,call)
                    if (before != null) skills.verified(user,call,before,resultValue(id))
                }
                // 滑块已由原操作入口反馈。其余动作复用胶囊名称，不在提示里回显输入内容。
                if (id == "slider_up" || id == "slider_down") return
                val caption = when (id) {
                    in LabTools.commands -> FeedbackText.command(id)
                    in LabTools.edits -> LabTools.label(id)
                    else -> call.title
                }
                show(if (sent) caption else "$caption（未执行）")
            }
        }
    }

    // 只核实能立即读到的状态，不轮询、不额外截屏。动作派发成功不代表已经改变。
    private fun resultValue(id: String): Int? = runCatching {
        when (id) {
            "volume_up","volume_down" -> audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            "show_labels" -> if (VoiceControlService.isLabelsVisible()) 1 else 0
            "show_grid" -> if (VoiceControlService.isGridShowing()) 1 else 0
            else -> null
        }
    }.getOrNull()

    private fun startChat(service: VoiceControlService, goal: String, page: Any?) {
        val from = origin(service,page)
        val tools = skills.context(goal,from.labels,from.grid)
        val job = LabChatTask(service,goal,conversation.history(),worker,::permitted,tools) { answer ->
            task = null
            if (!permitted()) return@LabChatTask
            when (val result = answer.plan) {
                null -> show(answer.error ?: "未能理解请求\n请换一种说法")
                is LabDialogue.Reply.Say -> reply(goal,result.text)
                is LabDialogue.Reply.Action -> propose(goal,result.call,from,tools)
                is LabDialogue.Reply.Navigate -> {
                    if (!conversation.acceptsNavigation(goal,result.goal)) show("你想打开哪个应用或页面？")
                    else if (page == null || page !== VoiceControlService.motionPage()) show("页面已切换\n请重新说出口令")
                    else navigate(service,result.goal,goal)
                }
                LabDialogue.Reply.Screen -> {
                    if (!conversation.canRead(goal)) show("请说「看屏幕」查看当前页面")
                    else if (page == null || page !== VoiceControlService.motionPage()) show("页面已切换\n请重新说出口令")
                    else {
                        val bound = LabViewFrame.activeWindow(service,readOnly = true)
                        if (bound == null || !LabSettings.screenEnabled(service)) describeMenu(service,goal)
                        else startScreen(goal,bound,false,readOnly = true)
                    }
                }
            }
        }
        task = job
        job.start()
    }

    // 部分应用禁止看图。仅本机报告已审核过的公开菜单名，不尝试截全屏。
    private fun describeMenu(service: VoiceControlService, goal: String) {
        val menu = LabNavigator(service,recoverNavigation = true).snapshot()
        val labels = menu?.targets.orEmpty().mapNotNull { LabNavigatorRules.label(it.label) }.distinct().take(4)
        val title = menu?.title?.let(LabNavigatorRules::title)
        val line = when {
            labels.isNotEmpty() -> "当前仅能读取菜单\n" + labels.joinToString("、")
            title != null -> "这页只能读到标题「$title」"
            else -> "当前页面不支持画面识别"
        }
        reply(goal,line)
    }

    private fun navigate(service: VoiceControlService, goal: String, user: String) {
        val phone = LabNavigationPhone(service,LabNavigatorRules.unambiguousGoal(goal))
        val job = LabTask(phone,service.packageName,goal,worker,::permitted,allowAction,actionDelay,user) { message,shortcut ->
            if ((task as? LabTask)?.reached == true) {
                val name = goal.substringAfter("打开",goal)
                skills.observed(user,LabTools.Call("navigate",name))
            }
            task = null
            route = shortcut
            if (shortcut != null) limit(20_000) { route = null }
            reply(user,message)
        }
        task = job
        job.start()
    }

    private fun startScreen(goal: String, bound: Pair<String,Int>, realtime: Boolean, readOnly: Boolean = false) {
        val service = VoiceControlService.labService() ?: return show("请先开启无障碍服务")
        val reading = !realtime && (readOnly || LabScreenAnswer.matches(goal) || LabConversation.asking(goal) ||
            LabConversation.quickLook(goal))
        if (!permitted() || !LabSettings.screenEnabled(context) || LabViewFrame.activeWindow(service,reading) != bound) {
            show("应用已切换（操作已停止）")
            return
        }
        if (!LabDialogue.safeText(goal)) return show("内容无法发送\n请换一种说法")
        val original = VoiceControlService.motionPage()
        val done: (String) -> Unit = { message ->
            val read = task as? LabScreenAnswer
            val seen = read?.answered == true && LabViewFrame.activeWindow(service,readOnly = true) == bound &&
                VoiceControlService.motionPage() === original
            visualWindow = if (seen) bound else null
            task = null
            reply(goal,message,visual = seen)
        }
        val job: LabJob = if (reading) {
            LabScreenAnswer(service,goal,bound,worker,::permitted,done,conversation.history())
        } else {
            val request = LabVisual.task(goal,realtime) ?: return show("请说明要查看的内容或操作目标")
            LabScreenTask(service,request,bound,worker,::permitted,allowAction,done)
        }
        task = job
        job.start()
    }
}

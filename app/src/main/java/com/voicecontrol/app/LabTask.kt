package com.voicecontrol.app

import java.util.concurrent.Executor
import com.voicecontrol.app.LabNavigationGuide.Step

/** 同一时间只做一件事。模型不能跨应用、发送指令或猜坐标，每一步都要重新核对页面。 */
internal class LabTask(
    private val nav: LabNavigationDevice,
    private val ownPackage: String,
    private val goal: String,
    private val worker: Executor,
    private val live: () -> Boolean,
    private val allowAction: () -> Boolean,
    private val actionDelay: () -> Long = { 0L },
    private val spoken: String = goal,
    private val finish: (String, VoiceShortcut?) -> Unit
) : LabJob {
    private val explicit = LabNavigatorRules.unambiguousGoal(goal)
    private val guide = LabNavigationGuide(explicit)
    private var journey: LabMenuJourney? = null
    private data class Waiting(val question: LabNavigationGuide.Question, val page: Any)
    @Volatile private var waiting: Waiting? = null
    private var assisted = false
    private var awaitingFinalPage = false
    val awaitingReply get() = waiting != null
    // 本人用语音显示编号、点选入口，同手指选择一样核对新标题。仍由原口令通道处理这次操作。
    fun acceptsLocalHelp(words: String): Boolean {
        if (!awaitingFinalPage && waiting?.question?.choices.isNullOrEmpty()) return false
        val text = LabVisual.spoken(words)
        return text in setOf("显示编号","显示数字","编号","显示标签") ||
            LabConversation.localCommand(text) && (text.startsWith("点击") ||
                DigitParser.parseBareNumber(text.removePrefix("第").removeSuffix("个").removeSuffix("号")) != null)
    }
    private val search = LabListSearch()
    private val progress = LabProgress(now())
    private val path = mutableListOf<String>()
    private var component = ""
    private var onlyOpen = false
    private var owner: String? = null
    private var destination: String? = null
    private var ahead = emptyList<String>()
    @Volatile private var canceled = false
    override val speech = LabSpeechHold()
    private fun now() = nav.now()
    private fun message(text: String) = nav.message(text)
    var reached = false
        private set
    private fun reached(reason: String, route: VoiceShortcut? = null) {
        reached = true
        stop(reason,route)
    }
    private fun stop(reason: String, route: VoiceShortcut? = null) {
        if (canceled) return
        cancel()
        finish(reason, route)
    }
    override fun cancel() {
        canceled = true
        waiting = null
        awaitingFinalPage = false
        nav.cancel()
    }
    private fun active() = !canceled && live() && nav.active() && progress.active(now())
    private fun canMove() = active() && speech.remaining(now()) == 0L
    private fun valid(): Boolean {
        if (!active()) {
            stop(if (!progress.active(now())) "查找超时\n请重试" else "已离开当前操作环境")
            return false
        }
        return true
    }
    private fun post(delay: Long = 0L, job: () -> Unit) {
        if (!canceled) nav.post(delay) {
            try { if (valid()) job() } catch (_: Exception) { stop("页面不可用（操作已停止）") }
        }
    }

    override fun start() {
        if (!LabPolicy.canAsk(goal) || !LabNavigatorRules.navigationIntent(goal) || LabNavigatorRules.injection(goal)) {
            stop("仅支持查找和打开页面")
            return
        }
        message(explicit?.let { "正在找「$it」" } ?: "正在查找入口")
        post(35_000) { stop("查找超时（操作已停止）") }
        val origin = nav.page()
        val launchGoal = LabNavigatorRules.launchGoal(goal)
        worker.execute {
            if (canceled) return@execute
            val entry = nav.prepare(launchGoal)
            post {
                val target = entry.target
                if (target == null && LabNavigatorRules.requiresApp(launchGoal)) {
                    stop("未能找到唯一的目标应用")
                    return@post
                }
                if (origin !== nav.page()) { stop("页面已变化（操作已停止）"); return@post }
                val foreground = nav.foregroundPackage()
                owner = target ?: foreground
                if (owner == null || owner == ownPackage) {
                    stop("请先打开目标应用或说出应用名称")
                    return@post
                }
                component = entry.component
                onlyOpen = entry.onlyOpen
                if (!onlyOpen && explicit != null && LabNavigatorRules.label(explicit) == explicit &&
                    LabPolicy.equivalent(LabNavigatorRules.unambiguousGoal(spoken),explicit) &&
                    LabNavigatorRules.navigationIntent(spoken) && LabPolicy.canAsk(spoken)) {
                    journey = LabMenuJourney(nav.memory.menus,requireNotNull(owner),explicit)
                }
                if (target != null && foreground != target) {
                    launch(launchGoal,origin)
                } else {
                    val current = nav.snapshot()
                    if (onlyOpen) reached("已打开目标应用")
                    else if (current != null && current.packageName == owner && ready(current)) inspect(current)
                    else awaitPage(null)
                }
            }
        }
    }

    // 动作过密时只延后尚未派发的这一步。等待结束后重新核对页面，不重试已发送的动作。
    private fun defer(screen: LabNavigator.Screen?, next: () -> Unit): Boolean {
        val speaking = speech.remaining(now())
        val delay = maxOf(speaking,actionDelay())
        if (delay <= 0) return false
        val page = nav.page()
        post(delay) {
            if (page == null || page !== nav.page() ||
                screen != null && !samePage(screen,page)) stop("页面已变化（操作已停止）")
            else next()
        }
        return true
    }

    private fun launch(goal: String, origin: Any?) {
        if (defer(null) { launch(goal,origin) }) return
        if (origin == null || origin !== nav.page() ||
            !allowAction() || !canMove() || !nav.openNamedApp(goal)) {
            stop("未能打开应用")
            return
        }
        message(explicit?.let { "正在打开应用并查找「$it」" } ?: "正在打开应用")
        awaitPage(null)
    }

    // 过渡页可能连续两帧都为空。没有可核对的入口时，给新页面留出加载时间。
    private fun ready(screen: LabNavigator.Screen) =
        onlyOpen || destination?.let { LabPolicy.equivalent(path.lastOrNull(),it) } == true ||
            screen.targets.isNotEmpty() || screen.back != null || screen.menu != null ||
            screen.title?.let { LabPolicy.equivalent(destination ?: explicit,it) } == true

    /** 只等待可见结果，不因网络慢或页面慢再次点击。 */
    private fun awaitPage(previous: String?) {
        val until = now() + 4200
        var seen: LabNavigator.Screen? = null
        fun tick() {
            if (now() >= until) { stop("未找到可用入口（操作已停止）"); return }
            if (onlyOpen && nav.foregroundPackage() == owner) { reached("已打开目标应用"); return }
            val screen = nav.snapshot()
            if (previous != null && screen != null && screen.packageName != owner) {
                stop("应用已切换（操作已停止）")
                return
            }
            // 有些页面只有标题和自绘内容。留出加载时间后仍无按钮，允许本人补上最后一步。
            if (screen != null && screen.packageName == owner && screen.fingerprint != previous &&
                (ready(screen) || now() >= until - 1800 && LabPolicy.equivalent(screen.title,path.lastOrNull().orEmpty()))) {
                if (seen == screen) { inspect(screen); return }
                seen = screen
            } else seen = null
            post(180,::tick)
        }
        post(260,::tick)
    }

    private fun inspect(screen: LabNavigator.Screen) {
        if (onlyOpen) { reached("已打开目标应用"); return }
        if (screen.packageName != owner) { stop("应用已切换（操作已停止）"); return }
        val dest = destination
        val title = screen.title
        val expected = dest ?: explicit
        journey?.arrived(screen)
        if (title != null && (LabPolicy.equivalent(expected,title) ||
                expected == null && goal.endsWith(title) && LabPolicy.mentioned(goal,title))) {
            val route = if (!assisted && search.pages == 0 && guide.canSave)
                routeFor(title,screen.packageName,component,path) else null
            reached(if (route == null) "已找到「$title」" else "已到「$title」\n可说「保存这条路线」",route)
            return
        }
        if (dest != null && LabPolicy.equivalent(path.lastOrNull(),dest)) {
            stop("已选择「${path.last()}」\n请核对页面")
            return
        }
        // 用户已说清目标，且只有一个同名入口可见，直接在本机核对并操作。
        val direct = if (explicit == null) LabPolicy.direct(screen,expected) else LabListSearch.visible(screen,explicit)
        if (direct != null) {
            destination = direct.label
            ahead = emptyList()
            click(screen,direct)
            return
        }
        if (LabListSearch.ambiguous(screen,explicit)) {
            stop("入口重名或被遮挡\n请按编号选择")
            return
        }
        // 目标本身始终优先。经验只选择下一行，仍走原来的页面复核、限速和防重入口。
        val learned = journey?.next(screen)
        if (learned != null) {
            ahead = emptyList()
            click(screen,learned)
            return
        }
        // 真正到达并稳定后才找下一个入口，临时返回绝不混入可复用的点击路径。
        if (performGuide(screen,guide.next(screen))) return
        if (screen.editorOpen && screen.targets.isEmpty()) {
            clarify(screen,"没看到可用的返回按钮")
            return
        }
        if (ahead.isNotEmpty()) {
            val next = LabPolicy.follow(screen,ahead.first())
            if (next != null) {
                ahead = ahead.drop(1)
                click(screen,next)
                return
            }
        }
        when (search.next(screen, explicit)) {
            LabListSearch.Decision.SCROLL -> { scroll(screen); return }
            LabListSearch.Decision.END -> { waitForGoal(screen,"当前列表中未找到目标"); return }
            LabListSearch.Decision.NONE -> ahead = emptyList()
        }
        if (screen.targets.isEmpty() || !progress.request(now())) {
            clarify(screen,"未找到明确入口")
            return
        }
        ask(screen)
    }

    private fun clarify(screen: LabNavigator.Screen, fallback: String) {
        if (!performGuide(screen,guide.clarify(screen))) waitForGoal(screen,fallback)
    }

    // 已走到中途但找不到最后一行时，给本人补上这一步的机会。只认目标页，不派发操作。
    private fun waitForGoal(screen: LabNavigator.Screen, fallback: String) {
        val trip = journey
        if (trip == null || !trip.canFinishManually(screen)) { stop(fallback); return }
        awaitingFinalPage = true
        message("未找到「${trip.goal}」入口\n可用编号打开")
        watchSelection(screen,null)
        post(10_000) { stop(fallback) }
    }

    // 只在提问或等本人完成时短暂核对。窗口事件优先，同窗口换页低频兜底，不订阅触摸或截屏。
    private fun watchSelection(before: LabNavigator.Screen, prompt: Waiting?) {
        val trip = journey ?: return
        if (!trip.eligible(before) || before.title == null) return
        val original = nav.page() ?: return
        var nextRead = now() + 900
        var seen: LabNavigator.Screen? = null
        fun tick() {
            if (waiting !== prompt) return
            val changed = original !== nav.page()
            if (!changed && seen == null && now() < nextRead) { post(240,::tick); return }
            nextRead = now() + 900
            val current = nav.snapshot()
            if (current == null || !trip.eligible(current)) {
                stop("页面已变化（操作已停止）")
                return
            }
            if (current.title == before.title || current.title == null) {
                seen = null
                post(if (changed) 600 else 240,::tick)
                return
            }
            if (current != seen) { seen = current; post(180,::tick); return }
            if (LabPolicy.equivalent(current.title,trip.goal)) {
                completedByUser(trip,current)
                return
            }
            val chosen = trip.manualChoice(before,current,prompt?.question?.choices.orEmpty())
            if (chosen == null) {
                stop("页面已变化（操作已停止）")
                return
            }
            waiting = null
            assisted = true
            ahead = emptyList()
            trip.selected(before,chosen)
            guide.moved(Step.Open(chosen))
            path.add(chosen.label)
            inspect(current)
        }
        post(240,::tick)
    }

    private fun performGuide(screen: LabNavigator.Screen, step: Step, confirmed: Boolean = false): Boolean {
        when (step) {
            Step.Unclear -> return false
            is Step.Open -> {
                ahead = emptyList()
                click(screen,step.target)
            }
            Step.Back -> {
                val page = nav.page()
                if (!valid()) return true
                if (defer(screen) { performGuide(screen,step,confirmed) }) return true
                if (page == null || screen.back == null || screen.packageName != owner ||
                    screen.hasDraft && !confirmed || !progress.allow(screen.fingerprint,screen.back.id,now()) ||
                    !allowAction() || !nav.back(screen) {
                        canMove() && (!screen.hasDraft || confirmed) && page === nav.page()
                    }) {
                    stop("返回按钮已变化（操作已停止）")
                    return true
                }
                guide.moved(step)
                journey?.back()
                ahead = emptyList()
                message("正在返回上页查找「$explicit」")
                awaitPage(screen.fingerprint)
            }
            is Step.Ask -> {
                val page = nav.page()
                if (page == null || !valid()) { stop("页面已变化（操作已停止）"); return true }
                val prompt = Waiting(step.prompt,page)
                guide.moved(step)
                waiting = prompt
                nav.message(step.prompt.text,question = true)
                if (step.prompt.choices.isNotEmpty()) watchSelection(screen,prompt)
                post(15_000) { if (waiting === prompt) stop("等待回复超时（操作已停止）") }
            }
        }
        return true
    }

    /** 只接受本次问题中的明确选项，原屏与当前屏必须一致。 */
    fun answer(text: String, heardPage: Any?): Boolean {
        val prompt = waiting ?: return false
        val choice = prompt.question.answer(text,prompt.question.screen) ?: return false
        waiting = null
        if (!valid()) return true
        val screen = prompt.question.screen
        if (prompt.page !== heardPage || !samePage(screen,prompt.page)) {
            stop("页面已变化（本步未执行）")
            return true
        }
        return performGuide(screen,choice,confirmed = true)
    }

    private fun samePage(screen: LabNavigator.Screen, page: Any?) =
        page != null && page === nav.page() && nav.snapshot() == screen

    /** 只向原列表发一次滚动。先核对前台窗口，再等同一列表连续两次稳定且行号或位置前进。 */
    private fun scroll(before: LabNavigator.Screen) {
        val page = nav.page() ?: return stop("无法确认当前窗口")
        if (!valid()) return
        if (defer(before) { scroll(before) }) return
        if (!progress.allow(before.fingerprint, 0, now()) || !allowAction()) {
            stop("已停止连续操作")
            return
        }
        if (!nav.scroll(before) { canMove() && page === nav.page() }) {
            stop("无法继续翻页（操作已停止）")
            return
        }
        message("正在向下查找（第 ${search.pages} 次）")
        val until = now() + 2_400
        var seen: LabNavigator.Screen? = null
        fun tick() {
            if (now() >= until) { stop("无法确认列表是否已滚动（操作已停止）"); return }
            val current = nav.snapshot()
            if (page !== nav.page() || current == null ||
                !LabListSearch.sameMenu(before, current)) {
                stop("页面已变化（操作已停止）")
                return
            }
            if (LabListSearch.advanced(before, current)) {
                if (seen == current) { inspect(current); return }
                seen = current
            } else seen = null
            post(210, ::tick)
        }
        post(320, ::tick)
    }

    private fun ask(screen: LabNavigator.Screen) {
        val page = nav.page() ?: return stop("无法确认当前窗口")
        val route = path.toList()
        worker.execute {
            if (!active() || page !== nav.page()) {
                post { changedWhilePlanning(screen) }
                return@execute
            }
            val answer = nav.ask(goal,screen,route) { active() && page === nav.page() }
            post {
                if (!samePage(screen,page)) { changedWhilePlanning(screen); return@post }
                val plan = answer.plan
                if (plan == null) {
                    if (answer.error != null) stop(answer.error) else clarify(screen,"未找到明确入口")
                    return@post
                }
                if (plan.ask.isNotEmpty()) {
                    if (!performGuide(screen,guide.clarify(screen,plan.ask))) waitForGoal(screen,"未找到明确入口")
                    return@post
                }
                val target = screen.uniqueTarget(plan.id)
                val expected = destination ?: explicit
                if (target == null || expected?.let { !LabPolicy.equivalent(it,plan.destination) } == true) {
                    stop("目标不明确（操作已停止）")
                    return@post
                }
                destination = plan.destination
                ahead = plan.next
                click(screen,target)
            }
        }
    }

    // 本人在模型回复前已走完，只核对结果。旧答复不再有机会点按钮。
    private fun changedWhilePlanning(before: LabNavigator.Screen) {
        val trip = journey
        val current = nav.snapshot()
        if (trip == null || !trip.canFinishManually(before) || current == null ||
            !trip.eligible(current) || !LabPolicy.equivalent(current.title,trip.goal)) {
            stop("页面已变化（操作已停止）")
            return
        }
        val page = nav.page()
        post(180) {
            if (!samePage(current,page)) stop("页面已变化（操作已停止）")
            else completedByUser(trip,current)
        }
    }

    private fun completedByUser(trip: LabMenuJourney, current: LabNavigator.Screen) {
        // 只有终态，没有后续操作。不能从用户补上的最后一步推测点击位置或生成快捷操作。
        trip.arrived(current)
        reached("已找到「${current.title}」")
    }

    private fun click(screen: LabNavigator.Screen, target: LabNavigator.Target) {
        if (!valid()) return
        if (defer(screen) { click(screen,target) }) return
        if (!progress.allow(screen.fingerprint,target.id,now()) || !allowAction()) {
            stop("已停止连续操作")
            return
        }
        if (!nav.click(screen,target.id,::canMove)) { stop("按钮已变化（操作已停止）"); return }
        journey?.selected(screen,target)
        guide.moved(Step.Open(target))
        path.add(target.label)
        message(if (explicit != null && !LabPolicy.equivalent(explicit,target.label))
            "正在从「${target.label}」找「$explicit」" else "正在打开「${target.label}」")
        awaitPage(screen.fingerprint)
    }

    companion object {
        internal fun routeFor(title: String, owner: String, component: String, path: List<String>): VoiceShortcut? {
            if (path.isEmpty() || path.size > 6 || path.any { LabNavigatorRules.label(it) != it } ||
                !VoiceShortcut.validName(title) || !LabPolicy.equivalent(path.last(),title)) return null
            if (component.isNotEmpty() && component.substringBefore('/') != owner) return null
            val source = when {
                component.isEmpty() -> ""
                owner == "com.android.settings" -> "设置"
                owner == "com.tencent.mm" -> "微信"
                else -> "目标应用"
            }
            return VoiceShortcut(title,source,component,path.map { ShortcutStep.Tap(it,owner,navigation = true) })
        }
    }
}

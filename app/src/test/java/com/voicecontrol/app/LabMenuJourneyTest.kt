package com.voicecontrol.app

import com.voicecontrol.app.LabNavigator.Screen
import com.voicecontrol.app.LabNavigator.Target
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor

/** 仅替换外部设备。启动、选入口、模型请求、等页面、取消和结束都走生产 LabTask。 */
class LabMenuJourneyTest {
    private val store = ShortcutMaintenanceTest.Preferences()
    private val owner = "org.example.player"
    private fun screen(title: String, vararg rows: String, app: String = owner): Screen =
        Screen("private-$title-${rows.joinToString()}",app,rows.mapIndexed { i,s ->
            Target(i+1,s,100,200+i*70)
        },title)

    private val home = screen("首页","搜索","我的","更多")
    private val mine = screen("我的","收藏","播放记录")
    private val history = screen("观看历史")
    private val plan = LabPolicy.Plan(2,"观看历史",emptyList())
    private val choice = LabPolicy.Plan(0,"",emptyList(),listOf(2,3))

    private inner class Phone(var current: Screen = home) : LabNavigationDevice {
        override val memory = LabMemory(store.prefs())
        private var epoch = Any()
        private var time = 0L
        private val jobs = mutableListOf<Pair<Long,()->Unit>>()
        var model: LabPolicy.Plan? = null
        var calls = 0
        val taps = mutableListOf<String>()
        val screens = mutableMapOf("我的" to mine, "播放记录" to history)
        val prompts = mutableListOf<String>()
        var result: String? = null
        var saved: VoiceShortcut? = null
        var launch: Screen? = null
        var scrollTo: Screen? = null
        var enabled = true
        var launches = 0
        var backTo: Screen? = null
        lateinit var task: LabTask

        override fun now() = time
        override fun post(delay: Long, job: () -> Unit) { jobs.add(time + delay to job) }
        override fun cancel() { jobs.clear() }
        override fun active() = enabled
        override fun page() = epoch
        override fun message(text: String, question: Boolean) { if (question) prompts.add(text) }
        override fun prepare(goal: String) = LabNavigationDevice.Launch(launch?.packageName)
        override fun openNamedApp(goal: String): Boolean {
            launches++
            userOpens(launch ?: return false)
            return true
        }
        override fun foregroundPackage() = current.packageName
        override fun snapshot() = current
        override fun click(screen: Screen, id: Int, live: () -> Boolean): Boolean {
            val next = LabNavigator.selected(screen,id,current)?.label ?: return false
            if (!live()) return false
            taps += next
            screens[next]?.let(::userOpens)
            return true
        }
        override fun scroll(screen: Screen, live: () -> Boolean): Boolean {
            if (!live() || current != screen) return false
            current = scrollTo ?: return false
            return true
        }
        override fun back(screen: Screen, live: () -> Boolean): Boolean {
            if (!live() || current != screen) return false
            userOpens(backTo ?: return false)
            return true
        }
        override fun ask(goal: String, screen: Screen, path: List<String>, live: () -> Boolean): LabModel.Answer<LabPolicy.Plan> {
            assertTrue(live())
            calls++
            return LabModel.Answer(model)
        }
        fun userOpens(next: Screen) { current = next; epoch = Any() }
        fun runFor(ms: Long = 36_000) {
            val until = time + ms
            var steps = 0
            while (jobs.isNotEmpty()) {
                val next = jobs.minBy { it.first }
                if (next.first > until) break
                check(++steps < 250)
                time = next.first
                jobs.remove(next)
                next.second()
            }
            time = until
        }
        fun start(words: String = "帮我找观看历史", executor: Executor = Executor { it.run() }) {
            assertEquals(words,LabConversation.Mode.NAVIGATE,LabConversation().mode(words))
            task = LabTask(this,"com.voicecontrol.app",words,executor,{true},{true}) { line,route ->
                result = line
                saved = route
            }
            task.start()
        }
        fun success(expected: List<String>, requests: Int = 0) {
            assertEquals("模型请求次数",requests,calls)
            assertEquals(expected,taps)
            assertTrue(result,task.reached)
        }
    }

    @Test fun firstTripPlansOnceThenNineNewSessionsNeedNoModelAndNoConfirmation() {
        val first = Phone()
        first.model = plan
        first.start()
        first.runFor()
        first.success(listOf("我的","播放记录"),1)
        for (index in 1..9) {
            val page = if (index % 3 == 0) mine else screen("首页","更多","热门","搜索","我的")
            val second = Phone(page)
            second.start(listOf("帮我找观看历史","查看播放记录","找历史记录")[index%3])
            second.runFor()
            second.success(if (page == mine) listOf("播放记录") else listOf("我的","播放记录"))
            assertTrue(second.prompts.isEmpty())
        }
    }

    @Test fun manuallyChoosingAnOfferedMenuDoesNotRequireRepeatingItOrTappingItAgain() {
        val first = Phone()
        first.model = choice
        first.start()
        first.runFor(50)
        assertTrue(first.task.awaitingReply)
        first.userOpens(mine)
        first.runFor()
        first.success(listOf("播放记录"),1)
        assertNull(first.saved)
        val second = Phone()
        second.start()
        second.runFor()
        second.success(listOf("我的","播放记录"))
    }

    @Test fun whenNothingMovedDoNotRememberOrTapTwice() {
        val stuck = Phone()
        stuck.screens.clear()
        stuck.model = plan
        stuck.start()
        stuck.runFor()
        assertFalse(stuck.task.reached)
        assertEquals(listOf("我的"),stuck.taps)
        assertTrue(store.data.isEmpty())
    }

    private fun teach() {
        val phone = Phone()
        phone.model = plan
        phone.start()
        phone.runFor()
        phone.success(listOf("我的","播放记录"),1)
        assertEquals(listOf(LabMenuMemory.Entry(owner,"观看历史","首页","我的")),phone.memory.menus.entries())
    }

    @Test fun usersActualSettingsLabelsFromDesktopMidwayOrAlreadyThereNeverChangeSize() {
        val settings = "com.android.settings"
        val root = screen("设置","更多设置","显示与亮度",app=settings)
        val display = screen("显示与亮度","外观","字体样式和大小",app=settings)
        val done = screen("字体样式和大小","显示大小",app=settings)
        for (index in 0..9) {
            val first = listOf(home,display,done,root)[index%4]
            val phone = Phone(first)
            phone.launch = root
            phone.screens["显示与亮度"] = display
            phone.screens["字体样式和大小"] = done
            phone.start(listOf("帮我找到调字号的地方","找字体","你帮我找一下调字体大小的地方")[index%3])
            phone.runFor()
            phone.success(when(first) {
                done -> emptyList()
                display -> listOf("字体样式和大小")
                else -> listOf("显示与亮度","字体样式和大小")
            })
            assertEquals(if (first == home) 1 else 0,phone.launches)
            assertTrue(phone.prompts.isEmpty())
        }
        assertEquals("同义目标和中途进入不能反复写入",1,store.writes)
    }

    @Test fun handsFreeSelectionCanTeachExactlyTheSameRoute() {
        val first = Phone()
        first.model = choice
        first.start()
        first.runFor(50)
        assertTrue(first.task.answer("选我的",first.page()))
        first.runFor()
        first.success(listOf("我的","播放记录"),1)
        val fresh = Phone()
        fresh.start()
        fresh.runFor()
        fresh.success(listOf("我的","播放记录"))
    }

    @Test fun verifiedPrefixSurvivesWhenUserCompletesTheLastStepAndNoShortcutIsInvented() {
        val first = Phone()
        first.model = plan
        val child = screen("我的").copy(back = Target(-1,"返回"))
        first.screens["我的"] = child
        first.start()
        first.runFor(800)
        assertTrue(store.data.isEmpty())
        assertNull(first.result)
        for (words in listOf("显示数字","点击13","十三")) assertTrue(words,first.task.acceptsLocalHelp(words))
        for (words in listOf("桌面","输入","返回","停止操作","打开相册")) assertFalse(words,first.task.acceptsLocalHelp(words))
        first.userOpens(history)
        first.runFor()
        first.success(listOf("我的"),1)
        assertFalse(first.task.acceptsLocalHelp("显示数字"))
        assertNull(first.saved)
        val fresh = Phone()
        fresh.start()
        fresh.runFor()
        fresh.success(listOf("我的","播放记录"))
    }

    @Test fun scrollingIsNotMemorizedAsAnActionAndReentryUsesTheVisiblePage() {
        val settings = "com.android.settings"
        val root = screen("设置","辅助功能","更多设置",app=settings)
        val id = LabListSearch.ListId(1,1,"private-list","RecyclerView",1080,2400)
        fun viewport(index: Int, vararg rows: String): Screen {
            val positions = (index..index+2).map {
                SwipeFallback.Row(it,NumberBadgeLayout.Bounds(0f,10f,600f,100f),it,0)
            }
            return screen("辅助功能",*rows,app=settings).copy(menu=LabListSearch.Menu(id,positions,4096))
        }
        val first = Phone(root)
        first.launch = root
        first.model = LabPolicy.Plan(1,"字号",emptyList())
        first.screens["辅助功能"] = viewport(0,"搜索")
        first.scrollTo = viewport(3,"字体设置")
        first.screens["字体设置"] = screen("文字大小",app=settings)
        first.start("找字体")
        first.runFor()
        first.success(listOf("辅助功能","字体设置"),1)
        assertNull(first.saved)
        val second = Phone(root)
        second.launch = root
        second.screens["辅助功能"] = viewport(1,"字体设置")
        second.screens["字体设置"] = screen("文字大小",app=settings)
        second.start("找字号")
        second.runFor()
        second.success(listOf("辅助功能","字体设置"))
        assertFalse(store.data.toString().contains("private"))
    }

    @Test fun leavingTheAppChoosingAnUnrelatedRowOrChangingTheGoalNeverTeaches() {
        for (page in listOf(mine.copy(packageName="another.app"),screen("收藏","播放记录"),
            mine.copy(editorOpen=true),mine.copy(hasDraft=true),home)) {
            val phone = Phone()
            phone.model = choice
            phone.start()
            phone.runFor(80)
            phone.userOpens(page)
            phone.runFor()
            assertFalse(phone.task.reached)
            assertTrue(phone.taps.isEmpty())
            assertTrue(store.data.isEmpty())
        }
    }

    @Test fun canceledOrUnstableChoicesCannotResumeEvenIfTheButtonAppearsLater() {
        for (action in 0..3) {
            val phone = Phone()
            phone.model = choice
            phone.start()
            phone.runFor(50)
            phone.userOpens(mine)
            phone.runFor(220)
            when (action) {
                0 -> phone.enabled = false
                1 -> phone.task.cancel()
                2 -> phone.userOpens(screen("书架","播放记录"))
                3 -> phone.userOpens(home)
            }
            phone.runFor()
            assertFalse(phone.task.reached)
            assertTrue(phone.taps.isEmpty())
            assertTrue(store.data.isEmpty())
        }
    }

    @Test fun aVerifiedIntermediateStepIsNotEnoughWithoutTheFinalTitle() {
        val first = Phone()
        first.model = plan
        first.screens["播放记录"] = screen("推荐")
        first.start()
        first.runFor()
        assertFalse(first.task.reached)
        assertTrue(store.data.isEmpty())
    }

    @Test fun newVisibleDestinationOverridesHistoryAndAnotherAppNeverBorrowsAnEntry() {
        teach()
        val direct = Phone(screen("首页","我的","播放记录"))
        direct.start()
        direct.runFor()
        direct.success(listOf("播放记录"))
        for (bad in listOf(home.copy(packageName="another.app"),home.copy(title="更多"),
            home.copy(title=null), home.copy(unavailable=listOf("我的")),screen("首页","我的","我的","搜索"),
            home.copy(hasDraft=true,editorOpen=true),home.copy(targets=emptyList()))) {
            val second = Phone(bad)
            second.start()
            second.runFor()
            assertTrue(bad.toString(),second.taps.isEmpty())
            assertFalse(second.task.reached)
        }
    }

    @Test fun aMovedEntryIsReplannedFromTheCurrentScreenAndReplacesOnlyItsOldHint() {
        teach()
        val changed = Phone(screen("首页","搜索","更多"))
        changed.model = plan
        changed.screens["更多"] = screen("更多","播放记录")
        changed.start()
        changed.runFor()
        changed.success(listOf("更多","播放记录"),1)
        assertEquals("更多",changed.memory.menus.entries().single().via)
        val fresh = Phone()
        fresh.screens["更多"] = screen("更多","播放记录")
        fresh.start()
        fresh.runFor()
        fresh.success(listOf("更多","播放记录"))
    }

    @Test fun aWrongLandingDiscardsTheHintWithoutRetryingTheSameTap() {
        teach()
        val changed = Phone()
        changed.screens["我的"] = screen("书架","更多")
        changed.start()
        changed.runFor()
        assertEquals(listOf("我的"),changed.taps)
        assertFalse(changed.task.reached)
        assertTrue(changed.memory.menus.entries().isEmpty())
    }

    @Test fun aTransientDetourToAnotherAppMustNotSeedOrResumeAMenu() {
        val phone = Phone()
        phone.model = plan
        phone.screens["我的"] = mine.copy(packageName="another.app")
        phone.start()
        phone.runFor(380)
        phone.userOpens(mine)
        phone.runFor()
        assertEquals(listOf("我的"),phone.taps)
        assertFalse(phone.task.reached)
        assertTrue(store.data.isEmpty())
    }

    @Test fun noWorkIsDispatchedWhenPermissionIsLostOrThePageChangesBeforePlanning() {
        for (cancel in listOf(true,false)) {
            val phone = Phone()
            val work = mutableListOf<Runnable>()
            phone.start(executor=Executor { work.add(it) })
            work.removeAt(0).run()
            phone.runFor(1)
            if (cancel) phone.task.cancel() else phone.userOpens(mine)
            work.removeAt(0).run()
            phone.runFor()
            assertTrue(phone.taps.isEmpty())
            assertEquals(0,phone.calls)
            assertTrue(store.data.isEmpty())
        }
    }

    @Test fun userArrivesWhileSecondRequestIsQueuedSoNoMoreRequestsOrClicks() {
        val phone = Phone()
        val work = mutableListOf<Runnable>()
        phone.model = plan
        phone.screens["我的"] = screen("我的","搜索","热门")
        phone.start(executor=Executor { work.add(it) })
        work.removeAt(0).run()
        phone.runFor(5)
        work.removeAt(0).run()
        phone.runFor(600)
        phone.userOpens(history)
        work.removeAt(0).run()
        phone.runFor()
        phone.success(listOf("我的"),1)
        assertNull(phone.saved)
        assertEquals("我的",phone.memory.menus.entries().single().via)
    }

    @Test fun aReturnFromChatCannotBecomePartOfAReusableShortcut() {
        val app = "com.tencent.mm"
        val chat = screen("消息",app=app).copy(title=null,editorOpen=true,back=Target(-1,"返回"))
        val phone = Phone(chat)
        phone.launch = chat
        phone.backTo = screen("首页","通讯录","发现","我",app=app)
        phone.screens["发现"] = screen("发现","朋友圈",app=app)
        phone.screens["朋友圈"] = screen("朋友圈",app=app)
        phone.start("帮我打开微信朋友圈")
        phone.runFor()
        phone.success(listOf("发现","朋友圈"))
        assertNull(phone.saved)
        assertEquals("发现",phone.memory.menus.entries().single().via)
        val draft = Phone(chat.copy(hasDraft=true))
        draft.launch = chat
        draft.start("帮我打开微信朋友圈")
        draft.runFor(500)
        assertTrue(draft.task.awaitingReply)
        assertFalse(draft.task.acceptsLocalHelp("点击1"))
        assertTrue(draft.taps.isEmpty())
    }
}

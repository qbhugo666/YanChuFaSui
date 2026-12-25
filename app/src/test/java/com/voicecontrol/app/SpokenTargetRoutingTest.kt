package com.voicecontrol.app

import com.voicecontrol.app.CommandRouting.Decision
import com.voicecontrol.app.SilentCommandRecovery.TextTapStatus
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** 模拟桌面上能实际点到的目标，串起正式命令、文字、应用纠错与最终动作。 */
class SpokenTargetRoutingTest {
    private val production = sequenceOf("src/main/assets", "app/src/main/assets")
        .map { File(it, "commands.json") }.first { it.isFile }.readText()
    private val matcher = CommandMatcher.fromJson(production)
    private val standard = SpokenTargetRouting.standard
    private val ordinary = CommandRouting.UtteranceContext(false, false, false)
    private val desktop = standard.appNames.toSet()

    @Test fun oneMergedUtteranceFindsOneWholeButtonOnce() {
        for (phrase in listOf("使用记录使用记录", "点击使用记录使用记录", "点击使用记录点击使用记录",
                "打开使用记录打开使用记录", "使用记录，使用记录")) {
            val attempts = mutableListOf<String>()
            assertEquals(phrase, "点击:使用记录", runPhrase(phrase, setOf("使用记录"), attempts = attempts))
            assertEquals(1, attempts.count { it == "使用记录" })
            assertEquals(CommandRouting.DictationContentDecision.InsertText(phrase),
                CommandRouting.planDictationContent(phrase))
        }
        assertEquals("点击:哔哩哔哩", runPhrase("哔哩哔哩", setOf("哔哩哔哩", "哔哩")))
        assertEquals("点击:看看看看", runPhrase("看看看看", setOf("看看看看", "看看")))
        assertNull(runPhrase("使用记录使用记录", setOf("查看使用记录")))
        assertNull(runPhrase("使用记录使用记录", setOf("使用")))
        val attempts = mutableListOf<String>()
        val plan = Decision.TapText("使用记录使用记录")
        val failed = standard.resolve(plan.target, plan, matcher) {
            attempts.add(it)
            TextTapStatus.UNAVAILABLE
        }
        assertNull(failed.fallback)
        assertEquals(listOf(plan.target), attempts)
    }

    @Test fun unreliableHalfOfAShortCommandCannotChooseADifferentAction() {
        for (word in listOf("清图","跟图","播说","播送","清途","删图")) {
            assertNull(word, runPhrase(word, emptySet()))
            assertEquals("点击:$word", runPhrase(word, setOf(word)))
        }
        for (word in listOf("清除","截图","播放","隐藏","暂停","删除","长按"))
            assertEquals(word, matcher.literal(word)?.action, runPhrase(word, emptySet()))
        assertEquals("double_tap", runPhrase("撞击",emptySet()))
        assertEquals("text_delete", runPhrase("会格",emptySet()))
    }

    private fun runPhrase(
        text: String,
        visible: Set<String> = desktop,
        ctx: CommandRouting.UtteranceContext = ordinary,
        commands: CommandMatcher = matcher,
        routing: SpokenTargetRouting = standard,
        attempts: MutableList<String> = mutableListOf(),
    ): String? {
        val plan = CommandRouting.planCommand(text, ctx, commands)
        if (plan is Decision.DispatchCommand) return plan.match.action
        if (plan !is Decision.TapText) return null
        val result = routing.resolve(text, plan, commands) { label ->
            attempts.add(label)
            if (label in visible) TextTapStatus.DISPATCHED else TextTapStatus.NOT_FOUND
        }
        if (result.status == TextTapStatus.DISPATCHED) {
            assertNull("点击已派发，不能再执行口令", result.fallback)
            return "点击:" + result.target
        }
        return result.fallback?.match?.action
    }

    @Test fun tapBeatsShoppingAppBeforeAnyWrongClick() {
        for (text in listOf("经点", "经典", "经电", "经典经典")) {
            for (ctx in listOf(ordinary, ordinary.copy(labelsVisible = true, visibleLabelCount = 20))) {
                val attempts = mutableListOf<String>()
                assertEquals(text, "tap", runPhrase(text, ctx = ctx, attempts = attempts))
                assertFalse("不能先点京东再补轻点", "京东" in attempts)
                assertEquals("tap", runPhrase(text, emptySet(), ctx))
            }
        }
    }

    @Test fun backgroundSpeechDoesNotMoveTheScreenByDirectionAlone() {
        for (text in listOf("我有天", "我又会", "我有钱", "我有点")) {
            assertNull(text, runPhrase(text, emptySet()))
            assertEquals("点击:$text", runPhrase(text, setOf(text)))
        }
        for ((dir, action) in listOf("上" to "swipe_up", "下" to "swipe_down",
            "左" to "swipe_left", "右" to "swipe_right")) {
            for (word in listOf("往${dir}滑", "往${dir}滚", "向${dir}滑动", "${dir}滑"))
                assertEquals(word, action, runPhrase(word, emptySet()))
        }
        assertEquals("swipe_up", runPhrase("生活动", emptySet()))
        val bound = CommandMatcher.fromJson(production, listOf("我有天" to "swipe_down"))
        assertEquals("swipe_down", runPhrase("我有天", commands = bound))
    }

    @Test fun doubleTapAndHomeDoNotCompeteOnTheWordScreen() {
        for (word in listOf("双击屏幕", "专机屏幕", "装机屏幕", "双机屏幕"))
            assertEquals(word, "double_tap", runPhrase(word, emptySet()))
        for (word in listOf("关机", "关机屏幕", "装机", "专机", "手机屏幕", "关闭屏幕"))
            assertNull(word, runPhrase(word, emptySet()))
        for (word in listOf("回主屏幕", "前往主屏幕", "回桌面", "桌面"))
            assertEquals(word, "go_home", runPhrase(word, emptySet()))
        assertEquals("点击:专机屏幕", runPhrase("专机屏幕", setOf("专机屏幕")))
        assertNull(runPhrase("点击专机屏幕", emptySet()))
        val bound = CommandMatcher.fromJson(production, listOf("专机屏幕" to "swipe_up"))
        assertEquals("swipe_up", runPhrase("专机屏幕", commands = bound))
    }

    @Test fun literalScreenTargetsAndExplicitRequestsKeepTheirMeaning() {
        for (word in listOf("经典", "景点", "经点", "抖婴")) {
            assertEquals("点击:$word", runPhrase(word, desktop + word))
        }
        assertEquals("点击:评论", runPhrase("点击评论", setOf("评论", "查看评论")))
        assertNull(runPhrase("点击评论", setOf("查看评论")))
        assertNull(runPhrase("点击经点"))
        assertNull(runPhrase("打开京冬"))
        assertEquals("点击:京东", runPhrase("打开京东"))
        assertEquals("点击:微信", runPhrase("点击微信"))
    }

    @Test fun namedEditingButtonDoesNotModifyTheText() {
        for (word in listOf("删除", "清空", "删字", "退格", "光标左移", "光标右移")) {
            assertNull(word, runPhrase("点击$word", emptySet()))
            assertEquals("点击:$word", runPhrase("点击$word", setOf(word)))
            assertEquals(matcher.matchExact(word)?.action, runPhrase(word))
        }
        val bound = CommandMatcher.fromJson(production, listOf("点击删除" to "swipe_left"))
        assertEquals("swipe_left", runPhrase("点击删除", setOf("删除"), commands = bound))
    }

    @Test fun explicitEditingProtectionDoesNotReplaceExistingControlCommands() {
        for (text in listOf("点击返回", "点击编号", "点击编号四", "点击编号十", "点击编号时",
            "点击编号神", "点击编号手", "点击轻点", "点击静音", "点击锁屏")) {
            val original = requireNotNull(matcher.matchStrict(text))
            for (ctx in listOf(ordinary, ordinary.copy(labelsVisible = true, visibleLabelCount = 18))) {
                assertEquals(text, Decision.DispatchCommand(original), CommandRouting.planCommand(text, ctx, matcher))
            }
        }
        assertEquals("show_quick_settings", runPhrase("打开控制中心"))
    }

    @Test fun aRepeatedAppNameCanBeOneRealWordOrTwoRequests() {
        assertEquals("点击:哔哩哔哩", runPhrase("比里比里"))
        assertEquals("点击:微信", runPhrase("微信微信"))
        assertEquals("点击:京东", runPhrase("京东京东"))
        assertEquals("点击:抖音", runPhrase("抖婴抖婴"))
    }

    @Test fun twoMatchingInitialsOrFinalsAloneDoNotJustifyAPhoneAction() {
        for (word in listOf("今天", "时间", "明天", "天猫")) {
            assertNull(word, runPhrase(word))
            assertEquals("点击:$word", runPhrase(word, setOf(word)))
        }
        // 口令原有的近音、退出安全守卫、个人绑定与长句容错仍在。
        assertNull(runPhrase("听见")) // 「轻点」与「停止」同分。
        assertNull(runPhrase("走出")) // 「退出」「清除」「删除」同分。
        val guarded = standard.resolve("退粗", Decision.TapText("退粗"), matcher) { TextTapStatus.NOT_FOUND }
        assertEquals(matcher.matchFuzzyDetailed("退粗"), guarded.fallback)
        assertEquals("exit_session", guarded.fallback?.match?.action)
        assertEquals("pinyin_fuzzy", guarded.fallback?.match?.method)
        val bound = CommandMatcher.fromJson(production, listOf("时间" to "go_home"))
        assertEquals("go_home", runPhrase("时间", commands = bound))
    }

    @Test fun historicalReturnAndMangledNumbersDoNotRegress() {
        for (word in listOf("反围", "反碗")) assertEquals(word, "go_back", runPhrase(word))
        for (word in listOf("现实", "电记忆", "辩几时宜", "电视", "电池")) {
            assertNull(word, runPhrase(word))
        }
    }

    @Test fun longerCommandsBenefitWithoutGuessingADestructiveAction() {
        assertEquals("show_quick_settings", runPhrase("供制中心"))
        assertEquals("show_quick_settings", runPhrase("下拉供制"))
        assertEquals("show_notifications", runPhrase("下拉动知"))
        assertEquals("volume_up", runPhrase("低高音量"))
        assertNull("删除与按住冲突，不能消歧成删除", runPhrase("删主"))
        assertEquals("点击:今日头条", runPhrase("今日头跳"))
    }

    @Test fun closeAppNamesWinAgainstWeakerCommands() {
        for ((said, name) in mapOf("京冬" to "京东", "金东" to "京东", "微心" to "微信",
            "抖婴" to "抖音", "抖印" to "抖音", "指呼" to "知乎", "小红叔" to "小红书")) {
            assertEquals(said, "点击:$name", runPhrase(said))
        }
        assertNull("找不到抖音也不能向右摇移", runPhrase("抖婴", emptySet()))
    }

    @Test fun weakGuessesCannotOpenAnAppOrTriggerAnUnrelatedCommand() {
        for (said in listOf("经常", "镜头", "经变", "清单")) {
            val attempts = mutableListOf<String>()
            assertNull(said, runPhrase(said, attempts = attempts))
            assertEquals(listOf(said), attempts)
        }
    }

    @Test fun noSecondActionAfterFailureOrIncompleteWindow() {
        for (status in listOf(TextTapStatus.UNAVAILABLE, TextTapStatus.FAILED)) {
            for (text in listOf("经点", "抖婴")) {
                val attempts = mutableListOf<String>()
                val result = standard.resolve(text, Decision.TapText(text), matcher) {
                    attempts.add(it)
                    if (text == "抖婴" && it == text) TextTapStatus.NOT_FOUND else status
                }
                assertEquals(status, result.status)
                assertNull(result.fallback)
                assertEquals(if (text == "抖婴") listOf("抖婴", "抖音") else listOf("经点"), attempts)
            }
        }
    }

    @Test fun compareNewCommandsAndNamesWithoutSpecialCases() {
        val commands = CommandMatcher.fromJson("""{"groups":[{"id":"demo","commands":[
            {"id":"a","command":"开灯","action":"lamp"},
            {"id":"b","command":"拍灯","action":"camera"}]}]}""")
        // gai/kai 比 gai/pai 更接近；同韵母不足以让不相关的应用抢走口令。
        assertEquals("lamp", runPhrase("该灯", setOf("盖岛"), commands = commands,
            routing = SpokenTargetRouting(listOf("盖岛"))))
        assertEquals("lamp", runPhrase("该灯", emptySet(), commands = commands))
    }

    @Test fun equalStrengthDoesNotDependOnListOrder() {
        for (names in listOf(listOf("京东", "晶东"), listOf("晶东", "京东"))) {
            val route = SpokenTargetRouting(names)
            assertNull(runPhrase("经冬", names.toSet(), routing = route))
            assertEquals("点击:京东", runPhrase("京东", names.toSet(), routing = route))
        }
        // 口令和应用同等接近时，也不能按先后顺序猜。
        assertNull(runPhrase("经点", setOf("青点"), routing = SpokenTargetRouting(listOf("青点"))))
    }

    @Test fun ownBindingAndNumberRecoveryKeepPriority() {
        val bound = CommandMatcher.fromJson(production, listOf("经点" to "swipe_up"))
        assertEquals("swipe_up", runPhrase("经点", desktop + "经点", commands = bound))
        val result = SpokenTargetRouting(listOf("医号")).resolve("一号", Decision.TapText("一号"), matcher) {
            assertEquals("一号", it)
            TextTapStatus.NOT_FOUND
        }
        assertEquals(matcher.matchFuzzyDetailed("一号"), result.fallback)
        assertEquals("go_back", runPhrase("放回"))
        assertEquals("show_labels", runPhrase("死边号"))
    }

    @Test fun allStandardAppNamesAndCommandsRemainAccessible() {
        for (name in standard.appNames) {
            assertEquals(name, "点击:$name", runPhrase(name))
        }
        for (word in matcher.hotwords()) {
            val plan = CommandRouting.planCommand(word, ordinary, matcher)
            if (plan is Decision.LongPressText) {
                assertNotNull(matcher.matchStrict(word))
            } else {
                assertEquals(word, matcher.matchExact(word)?.action, runPhrase(word))
            }
        }
    }

    @Test fun inputTextNumbersAndGridsBypassAppCorrection() {
        for (word in listOf("经点", "经常", "京东", "经典", "点击评论")) {
            assertEquals(CommandRouting.DictationContentDecision.InsertText(word),
                CommandRouting.planDictationContent(word))
        }
        assertTrue(CommandRouting.planCommand("点击十二", ordinary, matcher) is Decision.TapNumber)
        assertTrue(CommandRouting.planCommand("点击第5格", ordinary.copy(gridShowing = true), matcher) is Decision.GridTapCell)
    }
}

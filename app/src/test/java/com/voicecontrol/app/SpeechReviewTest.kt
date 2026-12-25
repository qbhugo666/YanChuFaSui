package com.voicecontrol.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test
import com.voicecontrol.app.CommandRouting.Decision
import com.voicecontrol.app.SpeechReview.Choice

class SpeechReviewTest {
    private val production = sequenceOf("src/main/assets", "app/src/main/assets")
        .map { File(it, "commands.json") }.first { it.isFile }.readText()
    private val commands = CommandMatcher.fromJson(production)

    @Test fun weakRepeatNeedsBothARecentMotionAndAWholeSpokenCommand() {
        val afterSwipe = labels.copy(lastActionPresent = true)
        for (first in listOf("", "我以前", "不以前", "以前", "一次")) {
            assertFalse(first, plan(first, afterSwipe) is Decision.Repeat)
            assertEquals(Choice.ORIGINAL, review(first, "重复一次"))
            val check = SpeechReview(first, commands, false, 17, emptySet(), null, afterMotion = true)
            assertTrue(first, check.needed())
            assertEquals(first, Choice.REVIEW, check.choose("重复一次"))
            for (second in listOf("", "以前", "不以前", "我以前", "一遍", "重复", "重富一",
                "再来一个", "重复一切", "不要重复一次", "重复一次是什么意思", "重复十一次", "再来0次"))
                assertNotEquals("$first / $second", Choice.REVIEW, check.choose(second))
            assertEquals(Choice.ORIGINAL, SpeechReview(first, commands, true, 17, emptySet(), null, true)
                .choose("重复一次"))
            assertEquals(Choice.ORIGINAL, SpeechReview(first, commands, false, 17, emptySet(),
                VoiceGrid.Page(VoiceGrid.DEFAULT), true).choose("重复一次"))
        }
        for ((index, n) in "一二三四五六七八九十".withIndex()) {
            for (verb in listOf("重复", "再来")) for (unit in listOf("次", "遍")) {
                val phrase = "$verb$n$unit"
                val check = SpeechReview("$n$unit", commands, false, 17, emptySet(), null, true)
                assertTrue(check.needed())
                assertEquals(phrase, Choice.REVIEW, check.choose(phrase))
                assertEquals(phrase, Decision.Repeat(index + 1), plan(phrase, afterSwipe))
            }
        }
    }

    @Test fun repeatReviewDoesNotOverrideAnotherActionOrGuessTheCount() {
        fun check(first: String) = SpeechReview(first, commands, false, 17, emptySet(), null, true)
        for (first in listOf("三次", "五十次", "不要", "不重复一次", "第一个", "点击一", "退出", "输入", "返回"))
            assertNotEquals(first, Choice.REVIEW, check(first).choose("重复一次"))
        assertNotEquals(Choice.REVIEW, check("我以前").choose("再来两次"))
        assertEquals(Choice.SKIP, check("重复一次").choose("请勿重复一次"))
        assertEquals(Choice.SKIP, check("付一次").choose("不重复一次"))
        for (word in listOf("重复五次", "请勿重复五次", "重负五次", "再来五次"))
            assertEquals(word, Choice.SKIP, check("五四").choose(word))
        for (n in listOf("三", "四", "五")) {
            val clipped = check("负${n}次")
            assertTrue(clipped.needed())
            assertEquals(Choice.ORIGINAL, clipped.choose("重复${n}次"))
            assertEquals(Choice.SKIP, clipped.choose("重复一次"))
        }
        assertEquals(Choice.SKIP, check("重复二次").choose("重复三次"))
        assertEquals(Choice.SKIP, check("第二").choose("第二次"))
        assertEquals(Choice.REVIEW, check("").choose("点击二"))
        val custom = CommandMatcher.fromJson(production, listOf("我以前" to "go_home","再来一遍" to "swipe_down"))
        assertEquals(Choice.ORIGINAL, SpeechReview("我以前", custom, false, 17, emptySet(), null, true)
            .choose("重复一次"))
        assertEquals(Choice.ORIGINAL, SpeechReview("", custom, false, 17, emptySet(), null, true)
            .choose("再来一遍"))
    }

    @Test fun repeatWordsInConversationDoNotTriggerClicksOrRepeat() {
        for (visible in listOf(true, false)) {
            val context = labels.copy(labelsVisible = visible, lastActionPresent = true)
            for (word in listOf("请勿重复一次","重复一次是什么意思","不要再来一次","重复的意思","重复一遍吗",
                "重复一遍嘛","重复不了","第一次","第二次","点十分","再来一个","重复一切的意思")) {
                assertEquals(word, Decision.IgnoreNumber, plan(word, context))
                assertEquals(CommandRouting.DictationContentDecision.InsertText(word), CommandRouting.planDictationContent(word))
            }
            assertEquals(Decision.Repeat(1), plan("重复一切", context))
            assertEquals(Decision.Repeat(1), plan("重复一次", context))
            assertEquals(Decision.Repeat(1), plan("我要重复一次", context))
            assertEquals(Decision.TapText("重复"), plan("点击重复", context))
            assertEquals(Decision.TapNumber(2), plan("第二个", context))
        }
        assertTrue(commands.negatesAction("不是以前", requireNotNull(commands.matchFuzzy("不是以前"))))
    }

    @Test fun fourAndTenRequireCredibleCountsRatherThanJustTheRepeatAction() {
        val ctx = labels.copy(lastActionPresent = true)
        for (word in listOf("重复诗词", "重复狮词", "农夫狮子", "重复事次", "重复是次")) {
            assertNull(word, CommandRouting.extractRepeatCount(word))
            assertEquals(word, Decision.IgnoreNumber, plan(word, ctx))
        }
        for (word in listOf("重复四次", "重复四词", "重复四节", "农富四子", "重复4次"))
            assertEquals(word, Decision.Repeat(4), plan(word, ctx))
        for (word in listOf("重复十次", "重复十字", "重复10次", "再来十遍"))
            assertEquals(word, Decision.Repeat(10), plan(word, ctx))
    }

    @Test fun staleMotionCannotReplayANewActionOrRunTwice() {
        val page = Any()
        for (dir in listOf("up", "down", "left", "right")) for (verb in listOf("swipe", "nudge")) {
            val action = "${verb}_$dir"
            val motion = requireNotNull(MotionRepeat.after(action, 1000L, page))
            assertTrue(motion.canDispatch(16000L, page, motion, action, false, true))
            assertFalse(motion.valid(999L, page))
            assertFalse(motion.valid(16001L, page))
            assertFalse(motion.valid(2000L, Any()))
            assertFalse(motion.valid(2000L, null))
            assertFalse(motion.canDispatch(2000L, page, MotionRepeat.after(action, 1000L, page), action, false, true))
            assertFalse(motion.canDispatch(2000L, page, motion, "tap", false, true))
            assertFalse(motion.canDispatch(2000L, page, motion, action, true, true))
            assertFalse(motion.canDispatch(2000L, page, motion, action, false, false))
        }
        for (action in listOf("tap", "long_press", "volume_up", "go_back", "lock_screen", "text_delete"))
            assertNull(MotionRepeat.after(action, 1000L, page))
        assertNull(MotionRepeat.after("swipe_up", 1000L, null))
    }

    @Test fun weakGuessCannotOverrideAContradictorySecondHearing() {
        for ((first, second, action) in listOf(Triple("停", "西平", "pause_media"),
            Triple("笑话", "又滑", "swipe_down"), Triple("小说法", "取消作法", "volume_down"))) {
            val review = SpeechReview(first, commands, false, 0, emptySet(), null)
            assertTrue(first, review.needed())
            assertEquals(first, Choice.ORIGINAL, review.choose(second))
            val guess = requireNotNull(commands.matchFuzzy(first)) { first }
            assertEquals(first, action, guess.action)
            val check = requireNotNull(review.fallbackCheck(second)) { second }
            assertTrue("$first / $second", check.contradicts(guess, commands))
            assertFalse(check.contradicts(guess.copy(method = "exact"), commands))
            assertFalse(check.contradicts(guess.copy(action = "exit_session"), commands))
        }
    }

    @Test fun fallbackCheckLeavesTrustedActionsAndBindingsAlone() {
        val review = SpeechReview("笑话", commands, false, 0, emptySet(), null)
        val guess = requireNotNull(commands.matchFuzzy("笑话"))
        assertNull(review.fallbackCheck(""))
        assertNull(review.fallbackCheck("笑话"))
        assertFalse(requireNotNull(review.fallbackCheck("下滑")).contradicts(guess, commands))
        val bound = CommandMatcher.fromJson(production, listOf("下滑" to "swipe_down"))
        assertFalse(requireNotNull(review.fallbackCheck("又滑")).contradicts(guess.copy(matchedWord = "下滑"), bound))
        for (first in listOf("退出", "继续", "点击评论", "向下滑动", "执行设置", "输入"))
            assertNull(SpeechReview(first, commands, false, 0, emptySet(), null).fallbackCheck("又滑"))
        assertNull(SpeechReview("笑话", commands, true, 0, emptySet(), null).fallbackCheck("又滑"))
    }
    private val labels = CommandRouting.UtteranceContext(false, true, false, 99)
    private fun plan(word: String, screen: CommandRouting.UtteranceContext = labels,
                     matcher: CommandMatcher = commands) = CommandRouting.planCommand(word, screen, matcher)
    private fun review(first: String, second: String, normal: Boolean = false, count: Int = 40,
                       sliders: Set<Int> = emptySet(), matcher: CommandMatcher = commands,
                       grid: VoiceGrid.Page? = null): Choice {
        val check = SpeechReview(first, matcher, normal, count, sliders, grid)
        return if (check.needed()) check.choose(second) else Choice.ORIGINAL
    }

    @Test fun wholeActionWithRealDigitsUsesVisibleLabelsOnly() {
        for (i in 1..99) {
            assertEquals(Decision.TapNumber(i, true), plan("电机$i"))
            assertEquals(Decision.LongPressNumber(i, true), plan("长案$i"))
            assertEquals(Decision.LongPressNumber(i), plan("长按第${i}个"))
        }
        for (word in listOf("电机二", "电击二", "惦记二", "点积第二个", "电机2号"))
            assertEquals(word, Decision.TapNumber(2, true), plan(word))
        for (word in listOf("长案二", "长安二", "常按第二个", "常安二", "长案两"))
            assertEquals(word, Decision.LongPressNumber(2, true), plan(word))
        for (word in listOf("点击人", "点子人", "电机人", "电机", "发电机二", "电机二代", "电影二",
            "电机一二十三", "长安寺", "常安吧", "电机是", "电机零", "长安街", "答案", "文案", "南案")) {
            val result = plan(word)
            assertFalse("$word $result", result is Decision.TapNumber || result is Decision.LongPressNumber)
        }
        assertEquals(Decision.IgnoreNumber, plan("电机二", labels.copy(visibleLabelCount = 1)))
        assertEquals(Decision.IgnoreNumber, plan("长案二", labels.copy(visibleLabelCount = null)))
        assertEquals(Decision.IgnoreNumber, plan("电机二", labels.copy(sliderNumbers = setOf(2))))
        assertFalse(plan("电机二", labels.copy(labelsVisible = false)) is Decision.TapNumber)
        assertFalse(plan("电机二", labels.copy(gridShowing = true)) is Decision.TapNumber)
        assertEquals(Decision.GridZoom(2), plan("第二个", labels.copy(gridShowing = true)))
        assertEquals(Decision.GridLongPress(2), plan("长按第二格", labels.copy(gridShowing = true)))
        assertEquals(Decision.TapNumber(2), plan("点击二", labels.copy(sliderNumbers = setOf(2))))
        assertEquals(Decision.LongPressNumber(2), plan("按住第二个"))
        assertTrue(plan("点七六") is Decision.Ambiguous)
    }

    @Test fun negativeAndDurationAreNotButtonNumbers() {
        for (word in listOf("别点二", "别点二十", "不要点2", "请勿点击二", "不要点击二", "不要电机二",
            "不要长按第二个", "不要再长按三", "请别按住十二", "要点击二", "长按五秒", "点击二次",
            "别点进二", "一点二", "领物点击二", "勿点击十一", "不要第二个", "不要点集事", "不要点集是",
            "不是点击四", "不是点击十", "不是点击时", "不是电几时", "请勿点集事",
            "不叫点击四", "试点几死", "试点击十", "是点击时", "不点击二", "不长按二",
            "节点二", "节点第十八", "憋点时", "这点时", "四点十分", "重点三", "到点二十六"))
            assertEquals(word, Decision.IgnoreNumber, plan(word))
        assertEquals(Decision.TapText("是"), plan("点击是"))
        assertEquals(Decision.IgnoreNumber, plan("点几是"))
        assertEquals(Decision.IgnoreNumber, plan("电机是"))
        assertEquals(Decision.TapNumber(10), plan("点击十"))
        assertEquals(Decision.TapNumber(4), plan("点击四"))
        assertTrue(commands.negatesAction("不要打开网格", requireNotNull(commands.matchStrict("不要打开网格"))))
        assertTrue(commands.negatesAction("视频正在播放", requireNotNull(commands.matchStrict("视频正在播放"))))
        assertEquals(Decision.TapNumber(2), plan("我要点击二"))
        for (text in listOf("点二", "请帮我点二", "再点二", "我要点二", "轻点二"))
            assertEquals(text, Decision.TapNumber(2), plan(text))
        assertEquals(Decision.TapNumber(18), plan("点击二十五点击十八"))
        val personal = CommandMatcher.fromJson(production, listOf("电机二" to "go_home", "答案" to "show_grid"))
        assertEquals("go_home", (plan("电机二", matcher = personal) as Decision.DispatchCommand).action)
        assertEquals(Choice.ORIGINAL, review("答案", "长按", matcher = personal))
        assertEquals(Choice.ORIGINAL, review("", "电机二", matcher = personal))
        for (word in listOf("电机二","点击二","长安","答案","嗯","嗯，我知道了","不要点击二"))
            assertEquals(CommandRouting.DictationContentDecision.InsertText(word), CommandRouting.planDictationContent(word))
    }

    @Test fun compareActionsAndNumbersBeforeAnyTap() {
        for (normal in listOf(false, true)) {
            assertEquals(Choice.SKIP, review("第二", "点击十二", normal))
            assertEquals(Choice.ORIGINAL, review("第二", "", normal))
            assertEquals(Choice.REVIEW, review("万二十", "长按二十", normal))
            for (word in listOf("二", "案二", "答案二")) {
                assertEquals(word, Choice.REVIEW, review(word, "长按二", normal))
                assertEquals(word, Choice.REVIEW, review(word, "长案二", normal))
                assertEquals(word, Choice.SKIP, review(word, "长按十二", normal))
                assertEquals(word, Choice.SKIP, review(word, "不要点击二", normal))
                assertEquals(word, Choice.ORIGINAL, review(word, "锁屏", normal))
            }
            assertEquals(Choice.REVIEW, review("七", "长按期", normal))
            assertEquals(Choice.REVIEW, review("十", "长按时", normal))
            assertEquals(Choice.SKIP, review("七", "长按时", normal))
            assertEquals(Choice.SKIP, review("一六", "点击六", normal))
            assertEquals(Choice.SKIP, review("七", "点击", normal))
            assertEquals(Choice.SKIP, review("七", "电机", normal))
            assertEquals(Choice.SKIP, review("二", "长按二", normal, sliders = setOf(2)))
            assertEquals(Choice.SKIP, review("二", "点击二", normal, count = 1))
            assertEquals(Choice.ORIGINAL, review("二", "长按二", normal, count = 0))
            assertEquals(Choice.ORIGINAL, review("二", "长按二", normal, grid = VoiceGrid.Page(VoiceGrid.DEFAULT)))
            assertEquals(Choice.ORIGINAL, review("二", "", normal))
            assertEquals(Choice.ORIGINAL, review("点击人", "点击二", normal))
            assertEquals(Choice.ORIGINAL, review("点击二", "长按二", normal))
        }
        assertEquals(Choice.REVIEW, review("", "点击二"))
        assertEquals(Choice.ORIGINAL, review("", "电机二"))
        assertEquals(Choice.ORIGINAL, review("", "长安"))
        assertEquals(Choice.ORIGINAL, review("", "点击二", normal = true))
        assertEquals(Choice.ORIGINAL, review("", "点击二", count = 0))
    }

    @Test fun clippedCommandNeedsNewAcousticEvidence() {
        for (word in listOf("答案", "文案", "南案", "档案")) {
            assertEquals(word, Choice.REVIEW, review(word, "长按", normal = true))
            assertEquals(word, Choice.ORIGINAL, review(word, word, normal = true))
            assertEquals(word, Choice.ORIGINAL, review(word, "锁屏", normal = true))
            assertEquals(word, Choice.ORIGINAL, review(word, "长按二", normal = true))
        }
        assertEquals(Choice.REVIEW, review("播放", "暂停播放"))
        assertEquals(Choice.ORIGINAL, review("播放", "锁屏"))
        assertEquals(Choice.REVIEW, review("一王格", "关闭网格"))
        assertEquals(Choice.REVIEW, review("六一光标", "右移光标", true))
        assertEquals(Choice.ORIGINAL, review("点击光标", "左移光标", true))
        assertEquals(Choice.ORIGINAL, review("左移光标", "右移光标", true))
        for (word in listOf("退出","继续","输入","点击十五","执行设置","直行设置","显示数字","别长按","清空","微信"))
            assertFalse(word, SpeechReview(word, commands, true, 40, emptySet(), null).needed())
    }

    @Test fun noCrossingScreenUtteranceOrSessionBoundaries() {
        val s = NumberReviewContext.Snapshot(4, "a", listOf("home", "back"))
        val request = NumberReviewContext.Request("u", 2, s)
        val live = NumberReviewContext.Live("u", 2, false, true, true, s.copy())
        assertNull(NumberReviewContext.targetRejection(request, live))
        assertEquals("enhanced_off", NumberReviewContext.rejection(request, live))
        for (changed in listOf(live.copy(active=false), live.copy(normalMode=false), live.copy(uid="v"),
            live.copy(generation=3), live.copy(snapshot=null), live.copy(snapshot=s.copy(packageName="b")),
            live.copy(snapshot=s.copy(targets=s.targets.reversed())), live.copy(snapshot=s.copy(windowId=5))))
            assertNotNull(NumberReviewContext.targetRejection(request, changed))
    }
}

package com.voicecontrol.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SpeechWindowTest {
    private val json = sequenceOf("src/main/assets", "app/src/main/assets")
        .map { File(it,"commands.json") }.first { it.isFile }.readText()
    private val matcher = CommandMatcher.fromJson(json)
    private fun hear(word: String, labels: Set<Int> = setOf(6)) =
        SpeechReview(word, matcher, false, 12, labels, null)

    @Test fun earlierStartKeepsTheOriginalEndAndLevelAndCannotCrossAModeChange() {
        val x = FloatArray(15040) { ((it % 47) - 23) * .001f }
        val primary = x.copyOfRange(6400,14400)
        val window = SpeechWindow()
        window.push(x, true)
        val onset = hear("再一个").onset(false)
        assertArrayEquals(x.copyOfRange(6400 - 2560,14400),
            window.consume(6400,primary,true,onset=onset),0f)
        window.reset()
        window.push(x.copyOfRange(0,4000),false)
        window.push(x.copyOfRange(4000,x.size),true)
        assertNull(window.consume(6400,primary,true,onset=onset))
        window.reset()
        window.push(x,true)
        assertNull(window.consume(6400,primary.copyOf().also { it[600] += .1f },true,onset=onset))
        window.reset()
        window.push(FloatArray(16000){ .01f },true)
        assertNull(window.consume(9600,FloatArray(6400){ .01f },true,onset=hear("嗯嗯").onset(false)))
    }

    @Test fun onlyRecoverAnEditWithTheMissingVerbAndExactlyTheSameArgument() {
        for ((first, second) in listOf("一个字" to "删一个字", "五个字" to "删除五个字",
            "严改成发炎的炎" to "把严改成发炎的炎")) {
            val review = hear(first)
            assertEquals(first, SpeechReview.Onset.EDIT_PREFIX, review.onset(false))
            assertEquals(SpeechReview.Choice.REVIEW, review.choose(second, true))
            assertNotEquals(SpeechReview.Choice.REVIEW, review.choose(first, true))
            assertNotEquals(SpeechReview.Choice.REVIEW, review.choose("删七个字", true))
            assertNotEquals(SpeechReview.Choice.REVIEW, review.choose("不要$second", true))
            assertNull(review.onset(true))
        }
        assertTrue(matcher.unsafeEditGuess("一个字", requireNotNull(matcher.matchStrict("一个字"))))
    }

    @Test fun onlyACompleteResetInTheLastWindowCanStartARound() {
        assertNull(matcher.matchFuzzy("同置密码"))
        assertEquals("show_notifications", matcher.matchFuzzy("同置中心")?.action)
        for (first in listOf("同志", "同置")) {
            assertNotEquals(SpeechReview.Onset.RESET, hear(first).onset(false))
            val during = SpeechScene(null, null, null, null, 1, true).review(first, matcher, false)
            assertEquals(SpeechReview.Onset.RESET, during.onset(false))
            assertEquals(SpeechReview.Choice.REVIEW, during.choose("重置", true))
            assertNotEquals(SpeechReview.Choice.REVIEW, during.choose("充值", true))
            assertNotEquals(SpeechReview.Choice.REVIEW, during.choose("重置密码", true))
            assertNotEquals(SpeechReview.Choice.REVIEW, during.choose(first, true))
            assertNull(during.onset(true))
        }
    }

    @Test fun editReviewEmphasizesConsonantsOnACopyAndRequiresTheCompleteCommand() {
        for ((first, word) in listOf("天空" to "清空", "分出" to "删除")) {
            val review = hear(first)
            val onset = requireNotNull(review.onset(false))
            val audio = FloatArray(16000) { (it % 23 - 11) * .01f }
            val primary = audio.copyOfRange(6400, 14800)
            val window = SpeechWindow()
            window.push(audio, true)
            val copy = requireNotNull(window.consume(6400, primary, true, onset = onset))
            assertEquals(onset.samples + primary.size, copy.size)
            assertEquals(audio[6400] - .92f * audio[6399], copy[onset.samples], .00001f)
            assertArrayEquals(audio.copyOfRange(6400, 14800), primary, 0f)
            val quiet = FloatArray(audio.size) { audio[it] / 10 }
            window.reset()
            window.push(quiet, true)
            assertArrayEquals(quiet.copyOfRange(6400 - onset.samples, 14800),
                window.consume(6400, quiet.copyOfRange(6400, 14800), true, onset = onset), 0f)
            assertEquals(SpeechReview.Choice.ORIGINAL, review.choose(first, true))
            assertEquals(SpeechReview.Choice.REVIEW, review.choose(word, true))
            assertNotEquals(SpeechReview.Choice.REVIEW, review.choose("别$word", true))
            // 外放时可以核对「分出」，但不能从「天空」推断清空。
            if (first == "分出") assertEquals(SpeechReview.Onset.DELETE, review.onset(true))
            else assertNull(review.onset(true))
        }
    }

    @Test fun restoredShortCommandsRequireTheSameAudioAndTheirOwnTypeOfEvidence() {
        for ((first,second) in listOf("再一个" to "下一个", "再一条" to "下一条",
                "分出" to "删除", "存储" to "删除", "跟图" to "删除", "答案" to "长按",
                "天空输入框" to "清空输入框", "监空输入框" to "清空输入框",
                "电梯声" to "电梯三", "十嗯" to "十二", "嗯嗯" to "十二")) {
            val check = hear(first)
            assertTrue(first, check.wantsWindow(clipAvailable=true))
            assertNotNull(first,check.onset(false))
            val verifiedDelete = first == "跟图" || first == "分出"
            if (verifiedDelete) assertEquals(SpeechReview.Onset.DELETE,check.onset(true))
            else assertNull(first,check.onset(true))
            assertEquals(first,SpeechReview.Choice.REVIEW,check.choose(second,true))
            assertNotEquals(first,SpeechReview.Choice.REVIEW,check.chooseDecoded(second,false,true))
            assertEquals(first, verifiedDelete, check.chooseDecoded(second,true,true) == SpeechReview.Choice.REVIEW)
            if (first != "答案") assertNotEquals(first,SpeechReview.Choice.REVIEW,check.choose(second,false))
            for (noise in listOf("截图", "播放", "退出", "发送", "点击八号按钮", "锁屏", "别删除"))
                assertNotEquals(first,SpeechReview.Choice.REVIEW,check.choose(noise,true))
        }
        for (text in listOf("下一个", "十二", "长按", "删除", "点击屏幕", "点击四", "退出", "锁屏",
                "嗯", "喂", "别删除", "清空", "使用记录", "执行设置")) assertNull(text,hear(text).onset(false))
        assertNotEquals(SpeechReview.Choice.REVIEW,hear("第一个").choose("下一个",true))
        assertNotEquals(SpeechReview.Choice.REVIEW,hear("嗯嗯",setOf(12)).choose("十二",true))
        assertNotEquals(SpeechReview.Choice.REVIEW,hear("十嗯").choose("十七",true))
        assertNotEquals(SpeechReview.Choice.REVIEW,hear("电梯声").choose("电梯六",true))
        assertNotEquals(SpeechReview.Choice.REVIEW,hear("跟图").choose("清空",true))
        assertNotEquals(SpeechReview.Choice.REVIEW,hear("嗯嗯").choose("三",true))
        assertNull(SpeechReview("再一个",matcher,false,0,emptySet(),VoiceGrid.Page(VoiceGrid.DEFAULT)).onset(false))
        val own = CommandMatcher.fromJson(json,listOf("再一个" to "go_back"))
        assertNull(SpeechReview("再一个",own,false,0,emptySet(),null).onset(false))
    }

    @Test fun playbackDeleteRequiresTheSamePrimaryAndAnExactSecondResult() {
        for (word in listOf("单图", "删图", "本图", "贪图", "清图", "跟图", "分储", "分除", "分出")) {
            for (normal in listOf(false, true)) {
                val review = SpeechReview(word, matcher, normal, 11, emptySet(), null)
                assertEquals(word, SpeechReview.Onset.DELETE, review.onset(true))
                assertTrue(word, review.wantsWindow(clipAvailable = true, playing = true))
                assertTrue(word, review.wantsWindow(clipAvailable = false, playing = true))
                assertTrue(word, review.reviewPlayback())
                val loose = SoftSpeech.Clip(FloatArray(8000), 8000, normal, playback = true)
                assertNull(review.listen(loose, 8000) { _, _ -> error("独立的外放片段不能补听删除") })
                assertEquals(word, SpeechReview.Choice.REVIEW, review.chooseDecoded("删除", true, true))
                assertNotEquals(word, SpeechReview.Choice.REVIEW, review.chooseDecoded("删除", false, true))
                for (second in listOf("", word, "清除", "别删除", "不要删除", "删除文件", "删一个字",
                        "删除五个", "删出", "清空", "输入", "截图", "锁屏", "退出")) {
                    assertNotEquals("$word / $second", SpeechReview.Choice.REVIEW,
                        review.chooseDecoded(second, true, true))
                }
            }
            assertEquals(CommandRouting.DictationContentDecision.InsertText(word),
                CommandRouting.planDictationContent(word))
        }
        for (first in listOf("", "读", "图", "清除", "清楚", "天空", "截图", "点击删图", "别图", "没图",
                "不图", "不要删图", "不要删除", "去图", "存储", "售出", "删除")) {
            val review = hear(first)
            assertNull(first, review.onset(true))
            assertNotEquals(first, SpeechReview.Choice.REVIEW, review.chooseDecoded("删除", true, true))
        }
        val own = CommandMatcher.fromJson(json, listOf("删图" to "go_back"))
        assertNull(SpeechReview("删图", own, false, 0, emptySet(), null).onset(true))
        assertNull(SpeechReview("删图", matcher, false, 0, emptySet(), VoiceGrid.Page(VoiceGrid.DEFAULT)).onset(true))
    }

    @Test fun aCutRepeatVerbNeedsTheSameSpeechAndMatchingCountAfterMotion() {
        for ((heard, full) in listOf("不一次" to "重复一次", "功夫两次" to "重复两次", "功夫五遍" to "重复五遍")) {
            val review = SpeechReview(heard, matcher, true, 10, emptySet(), null, afterMotion = true)
            assertNull(heard, hear(heard).onset(true))
            assertEquals(heard, SpeechReview.Onset.REPEAT, review.onset(true))
            assertTrue(review.onset(true)!!.needsLead)
            assertEquals(heard, SpeechReview.Choice.REVIEW, review.chooseDecoded(full, true, true))
            for (other in listOf(heard, "重复六次", "重复三遍", "不要重复一次", "点击十", "删除"))
                assertNotEquals(heard, SpeechReview.Choice.REVIEW, review.chooseDecoded(other, true, true))
            assertNotEquals(heard, SpeechReview.Choice.REVIEW, review.chooseDecoded(full, false, true))
        }
        for (word in listOf("不会一次", "不要一次", "重复五次", "请说两次", "功夫两天", "功夫十一次", "试一次"))
            assertFalse(word, MotionRepeat.unclearVerb(word))
    }

    @Test fun aSimilarTaskNounRequiresTheCompleteNavigationCommandInTheSameAudio() {
        val review = hear("推荐任务")
        assertEquals(SpeechReview.Onset.RECENTS, review.onset(true))
        assertEquals(SpeechReview.Choice.REVIEW, review.chooseDecoded("最近任务", true, true))
        assertNotEquals(SpeechReview.Choice.REVIEW, review.chooseDecoded("最近任务", false, true))
        for (word in listOf("推荐任务", "完成任务", "后台任务", "别打开最近任务", "退出"))
            assertNotEquals(word, SpeechReview.Choice.REVIEW, review.chooseDecoded(word, true, true))
        for (word in listOf("完成任务", "查看任务", "对这个任务", "别做任务", "最近任务"))
            assertNull(word, hear(word).onset(true))
    }

    @Test fun aMissingCountNeedsTheOriginalAudioAndARecentSwipe() {
        for (heard in listOf("重复生次", "重复宣次", "重复算次", "重复审次")) {
            val review = SpeechReview(heard, matcher, true, 15, emptySet(), null, afterMotion = true)
            assertEquals(SpeechReview.Onset.REPEAT_COUNT, review.onset(false))
            assertNull(review.onset(true))
            assertEquals(SpeechReview.Choice.REVIEW, review.chooseDecoded("重复三次", true, false))
            assertNotEquals(SpeechReview.Choice.REVIEW, hear(heard).chooseDecoded("重复三次", true, false))
            for (other in listOf(heard, "重复四次", "重复十次", "重复三遍", "再来三次", "不要重复三次")) {
                assertNotEquals(other, SpeechReview.Choice.REVIEW, review.chooseDecoded(other, true, false))
            }
        }
        for (other in listOf("重复上次", "重复下次", "重复几次", "重复三次", "不要重复", "上次"))
            assertFalse(MotionRepeat.unclearCount(other))
    }

    @Test fun aNegativePrefixCannotTriggerEditReviewOrBlockAQuietExit() {
        for (text in listOf("未出", "没出", "莫出", "否出", "别出", "不出")) {
            val check = hear(text)
            assertNull(text, check.onset(false))
            assertNotEquals(text, SpeechReview.Choice.REVIEW, check.choose("删除", true))
        }
        assertEquals(SpeechReview.Choice.REVIEW, hear("未出").choose("退出"))
    }

    @Test fun matchedButtonAndFocusMustStillBelongToTheUtterance() {
        val page = Any()
        val visible = NumberReviewContext.Snapshot(4,"any",List(12) { "button-$it" })
        val scene = SpeechScene(visible,null,page,null,0L)
        fun current(s:String, targets:NumberReviewContext.Snapshot? = visible, latest:Boolean = true, here:Any?=page) =
            scene.permits(s,null,targets,here,latest,0L,null,null,false)
        for (s in listOf("十二","电梯三","下一个")) {
            assertTrue(current(s))
            assertFalse(current(s,latest=false))
            assertFalse(current(s,here=Any()))
        }
        assertFalse(current("十二",visible.copy(windowId=9)))
        assertFalse(current("电梯三",null))
        assertNull(CursorExecutionGuard.previousCharacter("你好",0))
        assertEquals(1,CursorExecutionGuard.previousCharacter("你好",2))
        assertEquals(1,CursorExecutionGuard.previousCharacter("你🙂",3))
        assertNull(CursorExecutionGuard.previousCharacter("你🙂",2))
    }

    @Test fun aPreviousSoundBeforeARealPauseDoesNotMaskTheOnset() {
        val noise = listOf(.03f,.02f,.02f,.01f,.007f,.006f,.0003f,.0003f,
            .0003f,.0003f,.0003f,.0005f,.003f,.003f,.001f,.0009f)
        val window = SpeechWindow()
        for (v in noise) window.push(FloatArray(800){v},true)
        val voice = FloatArray(10560){ .04f }
        window.push(voice,true)
        assertEquals(10560 + 5120,window.consume(12800,voice,true,onset=hear("嗯嗯").onset(false))?.size)
        val hide = hear("清除")
        assertEquals(SpeechReview.Choice.SKIP,hide.choose("删除",true))
        assertEquals(SpeechReview.Choice.SKIP,hide.choose("先除",true))
        assertEquals(SpeechReview.Choice.SKIP,hide.choose("不要清除",true))
        assertEquals(SpeechReview.Choice.ORIGINAL,hide.choose("清楚",true))
        assertEquals(SpeechReview.Choice.ORIGINAL,hide.choose("清除",true))
        assertEquals(SpeechReview.Choice.ORIGINAL,hear("不一次").choose("重复一次",true))
        val afterSwipe = SpeechReview("不一次",matcher,true,10,emptySet(),null,true)
        assertEquals(SpeechReview.Choice.REVIEW,afterSwipe.choose("重复一次",true))
        assertEquals(SpeechReview.Choice.ORIGINAL,afterSwipe.choose("重复两次",true))
        assertNotEquals(SpeechReview.Choice.REVIEW,afterSwipe.choose("不重复一次",true))
    }

    @Test fun onlyOneContinuousSliceEvenWhenBufferWraps() {
        val audio = FloatArray(320 * 230) { (it % 97 - 48) * .01f }
        val window = SpeechWindow()
        for (i in audio.indices step 320) window.push(audio.copyOfRange(i,i+320),true)
        val primary = audio.copyOfRange(60000,68000)
        val checked = requireNotNull(window.consume(60000,primary,true))
        assertEquals(11200,checked.size)
        for (i in checked.indices) assertEquals(audio[58400+i] * 1.25f,checked[i],.000001f)
        assertNull(window.consume(60000,primary,true))
    }

    @Test fun neverJoinDifferentUtterancesModesOrRecorders() {
        val window = SpeechWindow()
        val frame = FloatArray(1600) { .06f }
        repeat(6) { window.push(frame,true) }
        assertNull(window.consume(3200,frame,false))
        window.push(frame,true)
        assertNull(window.consume(9600,frame,true))
        window.push(frame,false)
        repeat(4) { window.push(frame,true) }
        assertNull(window.consume(14400,frame.copyOf().apply { this[100] = .07f },true))
        window.reset()
        assertNull(window.consume(1600,frame,true))
        window.push(frame,true)
        window.push(frame,true)
        assertEquals(3200,window.consume(1600,frame,true)?.size)
    }

    @Test fun onlyContinuousVoiceBeforeTheCutCanRequestAnExtraVeto() {
        fun sample(loud: Set<Int>, split: Boolean = false, frames: Int = 12): FloatArray? {
            val window = SpeechWindow()
            for (offset in frames downTo 1) window.push(
                FloatArray(800) { if (offset in loud) .003f else .0003f },!split || offset != 5)
            val primary = FloatArray(6400) { .03f }
            window.push(primary,true)
            return window.consume(800*frames,primary,false,true)
        }
        assertNull(sample(emptySet()))
        assertNull(sample((1..12).toSet()))
        assertNull(sample((1..16).toSet(),frames=16))
        assertEquals(12800,requireNotNull(sample((1..12).toSet(),frames=16)).size)
        assertNull(sample(setOf(3,4,5)))
        assertNull(sample(setOf(1,2,3)))
        assertNull(sample(setOf(1,2,3,4,5),true))
        assertEquals(12800,requireNotNull(sample(setOf(1,2,3,4))).size)
        assertTrue(hear("好小").checkLead())
        assertTrue(hear("显示数字").checkLead())
        assertFalse(hear("退出").checkLead())
        assertFalse(hear("天空").checkLead())
        assertFalse(hear("加六").checkLead())
        assertFalse(hear("低六").checkLead())
        assertEquals(SpeechReview.Choice.SKIP,hear("显示数字").vetoOnly("别显示数字"))
        assertEquals(SpeechReview.Choice.SKIP,hear("好小").vetoOnly("声音好小"))
        assertEquals(SpeechReview.Choice.ORIGINAL,hear("返回").vetoOnly("帮我返回"))
        assertEquals(SpeechReview.Choice.ORIGINAL,hear("又移光标").choose("右移光标",true,true))
    }

    @Test fun aLeadOnlyVetoMustNotTakeOverAnExistingQuietReview() {
        val center = hear("中心")
        assertFalse(center.checkLead(clipAvailable=true))
        assertTrue(center.checkLead(clipAvailable=true,playing=true))
        assertTrue(center.checkLead(clipAvailable=false))
        assertEquals(SpeechReview.Choice.REVIEW,center.choose("通知中心"))
        assertEquals(SpeechReview.Choice.REVIEW,center.choose("控制中心"))
        assertEquals(SpeechReview.Choice.SKIP,center.choose("不用打开控制中心"))
        assertEquals(SpeechReview.Choice.SKIP,hear("好小").choose("声音好小"))
        assertEquals(SpeechReview.Choice.SKIP,hear("回山").vetoOnly("别回山"))
        assertEquals(SpeechReview.Choice.ORIGINAL,hear("回山").vetoOnly("往回山"))
    }

    @Test fun oneWordInTheSkyIsNotPermissionToDeleteText() {
        for (word in listOf("天空","星空","晴空")) {
            val check = hear(word)
            assertTrue(check.wantsWindow())
            assertEquals(SpeechReview.Choice.ORIGINAL,check.choose("清空"))
            assertEquals(SpeechReview.Choice.ORIGINAL,check.choose(word,true))
            assertEquals(SpeechReview.Choice.REVIEW,check.choose("清空",true))
            assertEquals(CommandRouting.DictationContentDecision.InsertText(word),CommandRouting.planDictationContent(word))
            assertTrue(matcher.unsafeEditGuess(word,requireNotNull(matcher.matchFuzzy(word))))
        }
        for (word in listOf("夜清空","清空购物车","别清空","清空吗")) {
            assertTrue(word,matcher.unsafeEditGuess(word,requireNotNull(matcher.matchStrict(word))))
        }
        for (word in listOf("清空","清空输入","清空输入框","请清空")) {
            assertFalse(word,matcher.unsafeEditGuess(word,requireNotNull(matcher.matchStrict(word))))
        }
    }

    @Test fun aFragmentOfAConversationIsNotAGridCommand() {
        assertNull(matcher.matchFuzzy("饮料价格"))
        for (text in listOf("隐藏网格","关闭王格","取消网格","藏网格")) {
            assertEquals(text,"hide_grid",(matcher.matchStrict(text) ?: matcher.matchFuzzy(text))?.action)
        }
        for (text in listOf("显示网格","显示王格","现思万格","欠思万格","网格","格子")) {
            assertEquals(text,"show_grid",(matcher.matchStrict(text) ?: matcher.matchFuzzy(text))?.action)
        }
    }

    @Test fun levelNeedsBothDirectionAndObjectOrADistinctAudioConfirmation() {
        for (verb in listOf("降低","调低","增加","调大")) {
            val word = verb + "饮料"
            val match = requireNotNull(matcher.matchFuzzy(word))
            assertFalse(word,matcher.lacksVolumeEvidence(word,match))
            assertEquals(matcher.literal(verb + "音量")?.action,match.action)
        }
        for (word in listOf("三的亮","点的量")) {
            assertTrue(word,hear(word).wantsWindow())
            assertEquals(SpeechReview.Choice.REVIEW,hear(word).choose("降低音量",true))
            assertEquals(SpeechReview.Choice.ORIGINAL,hear(word).choose(word,true))
        }
        assertEquals(SpeechReview.Choice.SKIP,hear("降低饮料").choose("增加音量",true))
        assertNull(matcher.volumePhrase("降低饮料价格"))
        assertNull(matcher.volumePhrase("不要饮料"))
    }

    @Test fun missingVerbIsOnlyRecoveredFromSameNumberAndVisibleSlider() {
        assertFalse(hear("第六").wantsWindow(clipAvailable = true))
        assertTrue(hear("加六").wantsWindow())
        assertEquals(SpeechReview.Choice.REVIEW,hear("加六").choose("增加六",true))
        assertEquals(SpeechReview.Choice.REVIEW,hear("第六").choose("降低六",true))
        assertEquals(SpeechReview.Choice.SKIP,hear("第六").choose("增加六",true))
        assertNotEquals(SpeechReview.Choice.REVIEW,hear("第六").choose("降低七",true))
        assertNotEquals(SpeechReview.Choice.REVIEW,hear("第六",emptySet()).choose("降低六",true))
        assertFalse(hear("退出").wantsWindow())
        assertFalse(hear("别清空").wantsWindow())
        assertFalse(hear("点击六").wantsWindow())
    }

    @Test fun taskByItselfIsNotANavigationRequest() {
        for (word in listOf("对这个任务","这个任务","那个任务","完成任务"))
            assertNotEquals(word,"open_recents",matcher.matchFuzzy(word)?.action)
        assertEquals("open_recents",matcher.matchStrict("最进任务")?.action)
        assertEquals("open_recents",matcher.literal("后台任务")?.action)
    }

    @Test fun quietNegativePrefixesVetoTruncatedCommands() {
        assertEquals(SpeechReview.Choice.SKIP,hear("下滑动").choose("不要向下滑动"))
        assertEquals(SpeechReview.Choice.SKIP,hear("演示网格").choose("不要显示完格"))
        assertEquals(SpeechReview.Choice.ORIGINAL,hear("退出").choose("不要退出"))
        assertNotEquals("long_press",matcher.matchFuzzy("去长安")?.action)
        assertEquals("long_press",matcher.matchStrict("长安")?.action)
        assertEquals("long_press",matcher.matchStrict("请长按")?.action)
    }

    @Test fun quietOnlyAdjustmentsNeedTheWholeVerbAndCurrentSlider() {
        for (text in listOf("降敌六","降第六","增家六")) {
            assertEquals(text,SpeechReview.Choice.REVIEW,hear("").choose(text))
            assertNotEquals(text,SpeechReview.Choice.REVIEW,hear("",setOf(7)).choose(text))
        }
        assertEquals(SpeechReview.Choice.REVIEW,hear("").choose("降低饮料"))
        for (text in listOf("第六","点的量","三的亮","别降敌六","降敌六个","天空"))
            assertNotEquals(text,SpeechReview.Choice.REVIEW,hear("").choose(text))
    }

    @Test fun playbackRequiresAnAlignedPrimaryAndAConsistentAction() {
        for ((heard,full) in listOf("上滑动" to "向上滑动", "低音量" to "降低音量",
                "加六" to "增加六", "近任务" to "最近任务")) {
            assertTrue(heard,hear(heard).wantsWindow(playing=true))
            assertEquals(heard,SpeechReview.Choice.REVIEW,hear(heard).choose(full,true,true))
            assertNotEquals(SpeechReview.Choice.REVIEW,hear(heard).choose(full,false,true))
        }
        for ((heard,full) in listOf("" to "增加音量","下滑动" to "向上滑动","滑动" to "向下滑动",
                "点的量" to "降低音量","天空" to "清空","第六" to "降低六","低六" to "降低七",
                "点击" to "点击六","别返回" to "返回","动" to "向上滑动")) {
            assertNotEquals(heard,SpeechReview.Choice.REVIEW,hear(heard).choose(full,true,true))
        }
    }
}

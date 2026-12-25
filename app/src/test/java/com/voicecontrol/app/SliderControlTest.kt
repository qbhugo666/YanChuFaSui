package com.voicecontrol.app

import com.voicecontrol.app.SliderControl.Range
import com.voicecontrol.app.SliderControl.Step
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SliderControlTest {
    private val json = listOf(File("src/main/assets/commands.json"), File("app/src/main/assets/commands.json"))
        .first { it.isFile }.readText()
    private val matcher = CommandMatcher.fromJson(json)
    private val labels = CommandRouting.UtteranceContext(false, true, true, visibleLabelCount = 24)
    private fun plan(s: String) = CommandRouting.planCommand(s, labels, matcher)

    @Test fun sameSoundVerbNeedsTheActualNumberedSliderAndCannotFallThroughToTap() {
        val visible = labels.copy(sliderNumbers = setOf(6, 18))
        for ((line, n, up) in listOf(Triple("降敌六",6,false), Triple("降第六",6,false),
            Triple("降底6",6,false), Triple("增家六",6,true), Triple("六号降敌",6,false),
            Triple("降敌十八号",18,false), Triple("降第18",18,false))) {
            val target = CommandRouting.Decision.AdjustSlider(n,up)
            assertEquals(line,target,SliderControl.spoken(line))
            assertTrue(line,LabConversation.localCommand(line))
            assertEquals(line,target,CommandRouting.planCommand(line,visible,matcher))
            for (context in listOf(labels, visible.copy(gridShowing=true), visible.copy(labelsVisible=false),
                visible.copy(sliderNumbers=setOf(4,5)))) {
                assertEquals(line,CommandRouting.Decision.IgnoreAdjustment,CommandRouting.planCommand(line,context,matcher))
            }
            assertEquals(CommandRouting.DictationContentDecision.InsertText(line),CommandRouting.planDictationContent(line))
        }
        for (line in listOf("不要降第六","别降敌六","降第六次","降敌六个","降第六吗","降敌六十十")) {
            assertEquals(line, CommandRouting.Decision.IgnoreAdjustment, CommandRouting.planCommand(line,visible,matcher))
        }
        val custom = CommandMatcher.fromJson(json, listOf("降敌六" to "go_home"))
        assertEquals("go_home",(CommandRouting.planCommand("降敌六",visible,custom) as CommandRouting.Decision.DispatchCommand).action)
        assertEquals(CommandRouting.Decision.TapNumber(6),CommandRouting.planCommand("点击六",visible,matcher))
    }

    @Test fun rapidRepeatsWaitBeforeDispatchRatherThanLosingTheSecondStep() {
        assertEquals(180L,SliderControl.repeatDelay(1620,1800,0))
        assertEquals(0L,SliderControl.repeatDelay(1800,1800,0))
        assertEquals(0L,SliderControl.repeatDelay(2030,1800,0))
        assertEquals(930L,SliderControl.repeatDelay(1620,1800,930))
    }

    @Test fun replayChecksOnlyTheOriginalSliderAtEveryStep() {
        val page = Any()
        val original = NumberReviewContext.Snapshot(7,"com.android.systemui",listOf("header","left","right"),setOf(2,3))
        val down = CommandRouting.Decision.AdjustSlider(2,false)
        val replay = requireNotNull(SliderControl.Replay.remember(down,original,page))
        assertEquals(down,replay.plan)
        assertNull(SliderControl.Replay.remember(down,original.copy(sliderNumbers=setOf(3)),page))
        assertNull(replay.current(original,Any()))
        assertNull(replay.current(null,page))
        for (changed in listOf(original.copy(windowId=8),original.copy(packageName="other"),
            original.copy(sliderNumbers=setOf(3)),original.copy(targets=listOf("header","right","left")),
            original.copy(targets=listOf("header","different","right")))) {
            assertNull(replay.current(changed,page))
        }
        assertEquals(SliderControl.stableLabel("亮度 52%"),SliderControl.stableLabel("亮度 50%"))
        assertNotEquals(SliderControl.stableLabel("音量 50%"),SliderControl.stableLabel("亮度 50%"))
        var live = original
        var level = 50f
        val host = object : CommandRouting.RepeatTask.Host {
            override fun dispatchRepeatAction(): Boolean {
                if (replay.current(live,page) == null) return false
                val step = SliderControl.step(Range(0f,100f,level,true), replay.plan.increase,true,false,false)
                level = (step as Step.Set).target
                return true
            }
            override fun recordOutcome(uid: String,text: String) {}
            override fun showBar(text: String) {}
            override fun currentUtteranceSeq() = 1
            override fun sessionActive() = true
        }
        val twice = CommandRouting.RepeatTask("test",2,1,host)
        assertTrue(twice.step())
        live = original.copy(targets=listOf("new header","left","right"))
        assertFalse(twice.step())
        assertEquals(46f,level,0f)
        val switched = CommandRouting.RepeatTask("test",2,1,host)
        assertTrue(switched.step())
        live = original.copy(targets=listOf("header","right","left"))
        assertFalse(switched.step())
        assertEquals(1,switched.executed)
        assertEquals(44f,level,0f)
    }

    @Test fun onlyCompleteRequestsIdentifyTheNumberAsASlider() {
        for (n in 1..90) {
            for ((verb, up) in listOf("增加" to true, "降低" to false, "减少" to false)) {
                val expected = CommandRouting.Decision.AdjustSlider(n, up)
                for (s in listOf("$verb$n", "$n$verb", "${n}号$verb", "${verb}编号$n"))
                    assertEquals(s, expected, plan(s))
            }
        }
        assertEquals(CommandRouting.Decision.AdjustSlider(5, true), plan("五号调高"))
        assertEquals(CommandRouting.Decision.AdjustSlider(5, false), plan("降低五"))
        assertEquals(CommandRouting.Decision.AdjustSlider(23, false), plan("第 二十三 个滑块调低".replace(" ", "")))
        assertEquals(CommandRouting.Decision.AdjustSlider(18, true), plan("调高十八号滑条"))
        assertEquals(CommandRouting.Decision.AdjustSlider(0, true), plan("增加0"))
        assertEquals(CommandRouting.Decision.AdjustSlider(0, false), plan("降低五十十"))
        for (s in listOf("不要增加五","降低5%","增加十五个","增加五十元","降低音量","增加音量","增加一点","增加误")) {
            assertNull(s, SliderControl.parse(s))
        }
        assertEquals("volume_up", (plan("增加音量") as CommandRouting.Decision.DispatchCommand).action)
        assertEquals("volume_down", (plan("降低音量") as CommandRouting.Decision.DispatchCommand).action)
        assertEquals(CommandRouting.Decision.TapNumber(5), plan("五"))
        assertEquals(CommandRouting.Decision.TapNumber(5), plan("点击五"))
        val bound = CommandMatcher.fromJson(json, listOf("增加五" to "go_home"))
        assertEquals("go_home", (CommandRouting.planCommand("增加五", labels, bound) as CommandRouting.Decision.DispatchCommand).action)
    }

    @Test fun noSliderFromDictationOrSilentNumberGuess() {
        for (s in listOf("增加5","降低五","五号调低","五增加")) {
            assertEquals(CommandRouting.DictationContentDecision.InsertText(s), CommandRouting.planDictationContent(s))
            assertFalse(SoftCommand.accept(s, matcher))
            assertNull(JointDecisionPolicy.actionOfDecision(plan(s)))
        }
    }

    @Test fun onlyVisibleSlidersQualifyForSoftSpeechAndFragmentsCannotTriggerClicks() {
        val shown = setOf(5, 7)
        for (word in listOf("增加五", "降低七", "调低5", "七号调高")) {
            assertEquals(word, SoftCommand.recover("", matcher, shown) { word })
            assertNull(SoftCommand.recover("", matcher, setOf(3)) { word })
        }
        for (word in listOf("增加五个", "增加五十元", "调第七", "不要降低五", "降低5%", "别调高第七个滑块")) {
            assertEquals(word, CommandRouting.Decision.IgnoreAdjustment, plan(word))
            assertFalse(SoftCommand.accept(word, matcher, shown))
        }
        assertNull(SoftCommand.recover("点击五", matcher, shown) { "增加五" })
        assertNull(SoftCommand.recover("别调高", matcher, shown) { "调高五" })
        val active = labels.copy(sliderNumbers = shown)
        fun onScreen(s: String) = CommandRouting.planCommand(s, active, matcher)
        assertEquals(CommandRouting.Decision.IgnoreAdjustment, onScreen("第七"))
        assertEquals(CommandRouting.Decision.TapNumber(7), onScreen("点击第七"))
        assertEquals(CommandRouting.Decision.TapNumber(7), onScreen("七"))
        assertEquals(CommandRouting.Decision.TapNumber(8), onScreen("第八"))
        assertFalse(onScreen("一二十三") is CommandRouting.Decision.TapNumber)
        val bound = CommandMatcher.fromJson(json, listOf("增加五" to "go_home"))
        assertFalse(SoftCommand.accept("增加五", bound, shown))
    }

    @Test fun smallStepsRespectMinimumAndMaximum() {
        fun adjust(r: Range, up: Boolean) = SliderControl.step(r, up, true, true, false)
        assertEquals(Step.Set(9f), adjust(Range(1f,10f,8f,true),true))
        assertEquals(Step.Set(7f), adjust(Range(1f,10f,8f,true),false))
        assertEquals(Step.Set(52f), adjust(Range(0f,100f,50f,true),true))
        assertEquals(Step.Set(52f), SliderControl.step(Range(0f,100f,50f,true),true,true,true,true,15))
        assertEquals(Step.Set(600f), SliderControl.step(Range(0f,1500f,500f,true),true,true,true,true,15))
        assertEquals(Step.Set(100f), adjust(Range(0f,100f,99f,true),true))
        assertEquals(Step.Set(-5f), adjust(Range(-5f,5f,-4f,true),false))
        assertEquals(Step.Set(.52f), adjust(Range(0f,1f,.5f,false),true))
        assertEquals(Step.Limit,adjust(Range(0f,1f,1f,false),true))
        assertEquals(Step.Limit,adjust(Range(0f,1f,0f,false),false))
        for (v in listOf(Float.NaN,Float.POSITIVE_INFINITY,3f,-1f))
            assertEquals(Step.Unsupported,adjust(Range(0f,1f,v,false),true))
        assertEquals(Step.Unsupported,adjust(Range(0f,0f,0f,false),false))
    }

    @Test fun noUnboundedIncreaseAndNoSecondAttemptAfterSettingProgress() {
        for (max in listOf(7, 10, 15, 16, 25, 100, 1500)) {
            for (i in 0..max) {
                val r = Range(0f,max.toFloat(),i.toFloat(),true)
                val up = SliderControl.step(r, true, true, true, true, 15)
                if (up is Step.Set) assertTrue(up.target > i && up.target <= max*.8f)
                if (i >= max*.8f) assertFalse(up is Step.Set)
                val down = SliderControl.step(r, false, true, true, true, 15)
                if (i > 0) assertTrue(down is Step.Set && down.target < i && down.target >= 0f)
            }
        }
        assertEquals(Step.Native, SliderControl.step(null, false, false, true, true))
        assertEquals(Step.Native, SliderControl.step(null, true, false, true, false))
        assertEquals(Step.Unsupported, SliderControl.step(null, true, false, true, true))
        assertEquals(Step.Unsupported, SliderControl.step(null, false, false, false, false))
        assertTrue(SliderControl.mayControlVolume(true,"slider"))
        assertTrue(SliderControl.mayControlVolume(false,"音量 48%"))
        assertFalse(SliderControl.mayControlVolume(true,"brightness_slider 亮度"))
        assertFalse(SliderControl.mayControlVolume(false,"对比度"))
    }

    @Test fun sameIdDifferentLocationDoesNotAuthorizeAnotherSlider() {
        val sample = requireNotNull(javaClass.getResource("/system-panels/hyperos-control-center.tsv"))
        val sliders = sample.readText().lineSequence().filter { it.startsWith("slider\t") }.toList()
        assertEquals(2, sliders.size)
        val left = "slider|left"
        val right = "slider|right"
        val before = NumberReviewContext.Snapshot(7, "com.android.systemui", listOf(left, right))
        assertTrue(SliderControl.sameTarget(before,before,1,right))
        assertFalse(SliderControl.sameTarget(before,before,1,left))
        assertFalse(SliderControl.sameTarget(before,before,2,right))
        assertFalse(SliderControl.sameTarget(before,before.copy(windowId=8),1,right))
        assertFalse(SliderControl.sameTarget(before,before.copy(packageName="another"),1,right))
        assertFalse(SliderControl.sameTarget(before,before.copy(targets=listOf(right,left)),1,left))
    }
}

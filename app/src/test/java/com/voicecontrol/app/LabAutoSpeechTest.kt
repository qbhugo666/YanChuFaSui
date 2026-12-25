package com.voicecontrol.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LabAutoSpeechTest {
    private val commands by lazy {
        CommandMatcher.fromJson(sequenceOf("src/main/assets","app/src/main/assets")
            .map { File(it,"commands.json") }.first { it.isFile }.readText())
    }

    @Test fun normalSpeechGoesThroughRealNumberTextLongPressAndGridRouting() {
        val labels = CommandRouting.UtteranceContext(false,true,false,9)
        fun plan(heard: String, context: CommandRouting.UtteranceContext = labels) =
            CommandRouting.planCommand(LabTranscript.choose("电机二",heard,false),context,commands)
        assertEquals(CommandRouting.Decision.TapNumber(2),plan("点击二。"))
        assertEquals(CommandRouting.Decision.TapNumber(2),plan("点击2"))
        assertEquals(CommandRouting.Decision.LongPressNumber(5),plan("长按5"))
        assertEquals(CommandRouting.Decision.TapText("评论"),plan("点击评论"))
        val grid = labels.copy(gridShowing=true,labelsVisible=false)
        assertEquals(CommandRouting.Decision.GridZoom(2),plan("第二格",grid))
        assertEquals(CommandRouting.Decision.GridTapCell(2),plan("点击2",grid))
        assertTrue(plan("向上滑动") is CommandRouting.Decision.DispatchCommand)
    }

    @Test fun dictationCanIncludeACommandAndForeignWordsWithoutExecutingThem() {
        for (phrase in listOf("点击二","直行设置","I use AI","今天去 B 站")) {
            val text = LabTranscript.choose("听错了",phrase,true)
            assertEquals(CommandRouting.DictationContentDecision.InsertText(phrase),
                CommandRouting.planDictationContent(text))
        }
    }

    @Test fun localStopAndNegativeIntentWinOverRemoteText() {
        for (stop in listOf("退出","退出助手","停止操作","继续")) {
            assertTrue(LabTranscript.immediate(stop,false))
            assertEquals(stop,LabTranscript.choose(stop,"点击二",false))
        }
        assertEquals("不要点击二",LabTranscript.choose("不要点击二","点击二",false))
        for (bad in listOf(null,"","。","点击\n二","二".repeat(513)))
            assertEquals("返回",LabTranscript.choose("返回",bad,false))
        assertEquals("点击二",LabTranscript.choose("","点击二",false))
        assertEquals("",LabTranscript.choose("点击二","嗯",false))
    }

    @Test fun startOfSpeechIsKeptOnceAndClearedBetweenContexts() {
        val head = LabSpeechHead()
        repeat(26) { frame -> head.append(ShortArray(320) { (frame*320+it).toShort() },320) }
        assertArrayEquals(ShortArray(8000) { (it+320).toShort() },head.take())
        assertEquals(0,head.take().size)
        head.append(shortArrayOf(7,8,9),3)
        head.clear()
        head.append(shortArrayOf(1,2,3),2)
        assertArrayEquals(shortArrayOf(1,2),head.take())
    }

    @Test fun earlySuccessTimeoutAndCancellationEachHaveOnlyOneOutcome() {
        val received = mutableListOf<String?>()
        val first = LabSpeechResult()
        first.reply("返回")
        first.listen { received.add(it) }
        first.reply("点击二")
        val second = LabSpeechResult()
        second.listen { received.add(it) }
        second.reply(null)
        second.reply("点击二")
        val third = LabSpeechResult()
        third.listen { received.add(it) }
        third.close()
        third.reply("点击二")
        assertEquals(listOf("返回",null),received)
    }

    @Test fun secondPhraseSettlesFirstOnceWithoutDroppingOrReordering() {
        val heard = mutableListOf<String>()
        val previous = LabSpeechResult()
        previous.listen { heard.add(LabTranscript.choose("增加五",it,false)) }
        previous.settle()
        val next = LabSpeechResult()
        next.listen { heard.add(LabTranscript.choose("听错了",it,false)) }
        next.reply("降低五")
        previous.reply("增加5")
        assertEquals(listOf("增加五","降低五"),heard)
    }

    @Test fun assistantFollowUpsNeedAnActualTaskAndExitIsExact() {
        for (goal in listOf("帮我打开微信，找到朋友圈","看屏幕，指出蓝色方块","实时操作，看到蓝色方块就点它"))
            assertEquals(goal,LabPolicy.followUp(goal)?.goal)
        for (goal in listOf("点击二","返回","删除","输入","停止操作","执行设置","我以前","转账给他","退出"))
            assertNull(goal,LabPolicy.followUp(goal))
        for (word in listOf("退出助手","退出小助手。","结束助手")) assertTrue(LabPolicy.leaveAssistant(word))
        for (word in listOf("退出","停止操作","退出助手再打开")) assertFalse(LabPolicy.leaveAssistant(word))
    }
}

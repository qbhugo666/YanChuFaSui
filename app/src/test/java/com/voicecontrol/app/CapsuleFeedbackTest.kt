package com.voicecontrol.app

import org.junit.Assert.*
import org.junit.Test

class CapsuleFeedbackTest {
    private val feedback = CapsuleFeedback()
    private val idle: String? = null

    @Test fun rawTranscriptsNeverShowOrChangeTheExpiryOfAnAction() {
        assertNull(feedback.present("识别：我以前", false, 0L))
        val success = feedback.present("向右滑动", false, 100L)!!
        assertEquals("向右滑动", success.text)
        assertNull(feedback.present("识别：三又滑动", false, 500L))
        assertNull(feedback.present(idle, true, 1599L))
        assertNull(feedback.present(idle, true, 1600L)!!.text)
        assertNull(feedback.present("识别：不以前", false, 1700L))
        assertEquals("没有编号 9", feedback.present("没有编号 9", false, 1750L, CapsuleFeedback.Tone.AMBER)!!.text)
    }

    @Test fun aNewResultGetsItsFullTimeEvenAfterWarningOrResumedAudio() {
        val warning = feedback.present("没有编号 9", false, 0L, CapsuleFeedback.Tone.AMBER)!!
        assertFalse(warning.showWave)
        assertEquals(2200L, warning.holdMs)
        val success = feedback.present("点击 2", false, 1800L)!!
        assertEquals("点击 2", success.text)
        assertFalse(success.showWave)
        assertEquals(1500L, success.holdMs)
        assertNull(feedback.present(idle, true, 2200L))
        assertNull(feedback.present(idle, true, 3299L))
        assertNull(feedback.present(idle, true, 3300L)!!.text)
    }

    @Test fun successiveActionsReplaceEachOtherImmediatelyButEachOwnsItsExpiry() {
        feedback.present("第一次", false, 0L)
        val next = feedback.present("返回", false, 1400L)!!
        assertEquals("返回", next.text)
        assertNull(feedback.present(idle, true, 1500L))
        assertNull(feedback.present(idle, true, 2899L))
        assertTrue(feedback.present(idle, true, 2900L)!!.showWave)
    }

    @Test fun statePromptsAndSafetySignalsTakePriorityAndHaveNoExpiry() {
        for (status in listOf("即将暂停", "无障碍已关闭，动作无法执行", "收音已暂停")) {
            feedback.present("已执行", false, 5L)
            val frame = feedback.present(status, true, 6L, CapsuleFeedback.Tone.AMBER)!!
            assertFalse(frame.showWave)
            assertEquals(0L, frame.holdMs)
        }
        for (status in listOf("长按模式", "听写中")) {
            val prompt = feedback.present(status, true, 10L)!!
            assertEquals(0L, prompt.holdMs)
            assertFalse(prompt.showWave)
            assertNotNull(prompt.text)
        }
    }

    @Test fun idleWordsInResultsAreNotSwallowedAndSessionsDontCarryOver() {
        val target = feedback.present("点击「正在聆听」", false, 0L)!!
        assertEquals("点击「正在聆听」", target.text)
        feedback.reset()
        assertNull(feedback.present(idle, true, 1L)!!.text)
    }

    @Test fun assistantReplacesTheMeterAndOnlyQuestionsStayForFifteenSeconds() {
        val message = feedback.assistantMessage(" 已打开设置\n正在查找字号 ", false, 10L)!!
        assertEquals("已打开设置 正在查找字号", message.text)
        assertEquals(2, message.maxLines)
        assertEquals(5_000L, message.holdMs)
        assertFalse(message.showWave)
        val question = feedback.assistantMessage("要调字号还是显示大小？", true, 100L)!!
        assertFalse(question.showWave)
        assertEquals(2, question.maxLines)
        assertEquals(15_000L, question.holdMs)
        assertNull(feedback.assistantMessage("  \t\n ", false, 120L))
        assertNull(feedback.present("识别：显示大小", false, 140L))
    }

    @Test fun longerAnswersFitNarrowScreensAndAllowTimeToRead() {
        for (length in 28..64) {
            val text = "字".repeat(length - 1) + "。"
            val answer = feedback.assistantMessage(text, false, 10L)!!
            assertEquals(text, answer.text)
            assertFalse(answer.showWave)
            // 320dp 窄屏，文字区域 224dp，按系统两倍字号每行约 8 字。
            assertTrue(answer.maxLines * 8 >= length)
            assertEquals(1_000L + 200L * length, answer.holdMs)
            val question = feedback.assistantMessage(text, true, 12L)!!
            assertEquals(answer.maxLines, question.maxLines)
            assertEquals(15_000L, question.holdMs)
        }
        val short = feedback.assistantMessage("已打开微信", false, 15L)!!
        assertEquals(2, short.maxLines)
        assertEquals(5_000L, short.holdMs)
        assertEquals(1, feedback.present("返回", false, 20L)!!.maxLines)
    }

    @Test fun userActionsAndExitCanReplaceQuestionsImmediately() {
        feedback.assistantMessage("打开哪一个？", true, 0L)
        val action = feedback.present("返回", false, 100L)!!
        assertEquals("返回", action.text)
        assertEquals(1, action.maxLines)
        assertEquals(1500L, action.holdMs)
        feedback.assistantMessage("还要继续吗？", true, 200L)
        assertNull(feedback.present(idle, true, 201L)!!.text)
        feedback.assistantMessage("继续吗？", true, 300L)
        assertEquals("小助手", feedback.present("小助手", true, 301L)!!.text)
    }

    @Test fun assistantCannotOverwriteAWarningOrReplayAnOldQuestion() {
        for (status in listOf("即将暂停", "无障碍已关闭，动作无法执行", "收音已暂停")) {
            feedback.assistantMessage("要继续吗？", true, 0L)
            val alert = feedback.present(status, true, 100L, CapsuleFeedback.Tone.AMBER)!!
            assertFalse(alert.showWave)
            assertTrue(alert.maxLines > 1)
            assertNull(feedback.assistantMessage("正在查找", false, 200L))
            assertNull(feedback.assistantMessage("打开哪一个？", true, 30_000L))
            assertNotNull(feedback.present("小助手", true, 31_000L))
            assertNotNull(feedback.assistantMessage("继续查找", false, 31_001L))
            feedback.reset()
        }
        feedback.present("没有编号 9", false, 100L, CapsuleFeedback.Tone.AMBER)
        assertNull(feedback.assistantMessage("换个入口？", true, 2299L))
        assertNotNull(feedback.assistantMessage("已找到", false, 2300L))
        feedback.present("即将暂停", true, 2400L, CapsuleFeedback.Tone.AMBER)
        feedback.reset()
        assertNotNull(feedback.assistantMessage("已开始", false, 2500L))
    }
    @Test fun onlyIdleShowsWavesAndWarningsHaveAnExplicitTone() {
        assertTrue(feedback.present(null, true, 0L)!!.showWave)
        for (name in listOf("静音", "点击 2", "听写中", "向右滑动", "重置")) {
            assertFalse(feedback.present(name, false, 10L)!!.showWave)
        }
        val warning = feedback.present("无障碍已关闭", true, 12L, CapsuleFeedback.Tone.RED)!!
        assertEquals(CapsuleFeedback.Tone.RED, warning.tone)
        assertEquals(0L, warning.holdMs)
        assertNull(feedback.assistantMessage("内容", false, 12_000L))
        assertTrue(feedback.present(null, true, 12_010L)!!.showWave)
    }

    @Test fun plainHistoryWorksWithBothOldRecordsAndNewResults() {
        assertEquals("返回", FeedbackText.result("→ 返回 ✅ 已执行"))
        assertEquals("点击「评论」", FeedbackText.result("→ 点击「评论」 ✅"))
        assertEquals("点击编号 2（已派发）", FeedbackText.result("→ 点击编号 2 ✅ 已派发"))
        assertEquals("返回", FeedbackText.result("→ 返回 · 已执行"))
        assertEquals("已是最低音量", FeedbackText.result("⚠️ 已是最低音量"))
        assertEquals("未触发操作", FeedbackText.result(""))
        assertEquals("今天 2 点", FeedbackText.plain("今天 2 点👨‍💻"))
        assertEquals("已找到", feedback.assistantMessage("✅ 已找到", false, 4L)!!.text)
        assertEquals("点击评论", FeedbackText.target("评论"))
        assertEquals("使用记录", FeedbackText.target("使用记录"))
        assertEquals("已长按", FeedbackText.target("测试一个超长按钮", true))
    }

    @Test fun everyStandardCommandHasOneNameAndAnExplicitFailureState() {
        val file = listOf(java.io.File("src/main/assets/commands.json"),
            java.io.File("app/src/main/assets/commands.json")).first { it.isFile }
        val actions = Regex("\"action\"\\s*:\\s*\"([^\"]+)\"").findAll(file.readText())
            .map { it.groupValues[1] }.toSet()
        assertTrue(actions.containsAll(listOf("swipe_up", "swipe_down", "go_back")))
        for (id in actions) {
            val name = FeedbackText.command(id)
            assertTrue(id, name.isNotBlank() && name != "操作完成" && name.length <= 4)
            assertEquals(name, FeedbackText.result(FeedbackText.outcome(name, true)))
            assertEquals("$name（未执行）", FeedbackText.result(FeedbackText.outcome(name, false)))
            assertEquals(name, FeedbackText.result("→ $name · 已执行"))
        }
        assertEquals("向上滑动", FeedbackText.command("swipe_up"))
        assertEquals("向下滑动", FeedbackText.command("swipe_down"))
        assertEquals("返回", FeedbackText.command("go_back"))
    }

    @Test fun feedbackKeepsTheCauseAndHowToContinue() {
        assertEquals("未找到原文", FeedbackText.SOURCE_NOT_FOUND)
        assertEquals("没有可重复的动作", FeedbackText.NO_REPEAT)
        assertEquals("当前滑块不支持语音调节", SliderControl.Result.UNSUPPORTED.feedback(false))
        assertEquals("滑块已达上限", SliderControl.Result.LIMIT.feedback(true))
        assertEquals("滑块已达下限", SliderControl.Result.LIMIT.feedback(false))
        assertEquals("已达 ${VoiceControlService.VOLUME_CAP_PERCENT}% 音量保护上限",
            SliderControl.Result.VOLUME_LIMIT.feedback(true))
        for (zoomed in listOf(true, false)) {
            val limit = FeedbackText.gridZoom(2, 12, true, true, zoomed)
            assertEquals("已到最小格\n请说「轻点」或「退回」", limit)
            val frame = feedback.present(limit, false, 100L)!!
            assertTrue(frame.maxLines >= 2 && frame.holdMs >= 3000L)
            assertEquals("返回", feedback.present("返回", false, 200L)!!.text)
        }
        assertEquals("第 2 格", FeedbackText.gridZoom(2, 12, true, false, true))
        assertEquals("当前网格仅有 12 格", FeedbackText.gridZoom(13, 12, true, false, false))
        assertEquals("网格细分失败", FeedbackText.gridZoom(2, 12, true, false, false))
        assertEquals("请先说「显示网格」", FeedbackText.gridZoom(2, 12, false, false, false))
        assertTrue(feedback.present(FeedbackText.NO_REPEAT, false, 100L)!!.holdMs > 1500L)
    }

    @Test fun statusFormattingDoesNotConsumeUserWordsOrInventSuccess() {
        assertEquals("已输入「返回 · 已执行」", FeedbackText.result("→ 已输入「返回 · 已执行」"))
        assertEquals("点击「已执行」", FeedbackText.result("→ 点击「已执行」 · 已执行"))
        assertEquals("点击编号 2（编号校正）", FeedbackText.result("→ 点击编号 2 · 已执行（编号校正）"))
        assertEquals("重复 2 次（已全部派发）", FeedbackText.result("→ 重复 2 次 · 已全部派发"))
        assertEquals("没有可重复的动作", FeedbackText.result("→ 还没有可重复的动作"))
        assertEquals("未找到原文", FeedbackText.result("→ 没找到原文"))
        val protection = feedback.present(FeedbackText.VOLUME_PROTECTION, false, 100L, CapsuleFeedback.Tone.AMBER)!!
        assertNull(feedback.assistantMessage("增加音量", false, 101L))
        assertEquals("增加音量", feedback.assistantMessage("增加音量", false, 100L + protection.holdMs)!!.text)
    }
}

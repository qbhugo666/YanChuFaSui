package com.voicecontrol.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class GeneralSpeechTest {
    private val json = sequenceOf("src/main/assets", "app/src/main/assets")
        .map { File(it, "commands.json") }.first { it.isFile }.readText()
    private val matcher = CommandMatcher.fromJson(json)
    private fun review(text: String, motion: Boolean = false, matches: CommandMatcher = matcher) =
        SpeechReview(text, matches, false, 20, emptySet(), null, motion)
    private fun cue(word: String) = (1..35).mapNotNull {
        CommandCue.fromEvent("<|SPECIAL_TOKEN_$it|>")
    }.single { it.word == word }

    @Test fun acousticEvidenceIsSeparateFromTheTranscript() {
        val double = cue("双击")
        for (heard in listOf("关机", "装机")) {
            val r = review(heard)
            assertNull(r.acoustic(null, null, false))
            assertEquals("双击", r.acoustic(double, null, false))
            assertNull(r.acoustic(double, "返回", false))
        }
        for (text in listOf("双击", "双机", "双击屏幕", "别双击", "点击七", "长按", "商店", "打开京东")) {
            assertNull(text, review(text).acoustic(double, null, false))
        }
        assertEquals("double_tap", matcher.matchStrict("双机")?.action)
        assertEquals("double_tap", matcher.matchStrict("双击")?.action)
        val own = CommandMatcher.fromJson(json, listOf("装机" to "go_back"))
        assertNull(review("装机", matches = own).acoustic(double, null, false))
        val grid = SpeechReview("关机", matcher, false, 0, emptySet(), VoiceGrid.Page(VoiceGrid.DEFAULT))
        assertNull(grid.acoustic(double, null, false))
        for (invalid in listOf("双击", "<|Speech|>", "<|SPECIAL_TOKEN_0|>", "<|SPECIAL_TOKEN_36|>",
                "请<SPECIAL_TOKEN_1>", "SPECIAL_TOKEN_1", "<|SPECIAL_TOKEN_1|>a"))
            assertNull(CommandCue.fromEvent(invalid))
    }

    @Test fun repetitionsNeedCurrentMotionAndConsistentEvidence() {
        val once = cue("重复一次")
        val three = cue("重复三次")
        val ambiguous = review("不会一次", true)
        assertEquals("重复一次", ambiguous.acoustic(once, "重复一次", false))
        assertNull(ambiguous.acoustic(once, "不会一次", false))
        assertNull(ambiguous.acoustic(null, "重复一次", false))
        assertNull(review("不会一次").acoustic(once, "重复一次", false))
        for (word in listOf("重复宣次", "重复审次")) {
            assertEquals("重复三次", review(word, true).acoustic(three, null, false))
            assertNull(review(word).acoustic(three, null, false))
            assertNull(review(word, true).acoustic(once, null, false))
            assertNull(review(word, true).acoustic(three, "重复两次", false))
        }
        for (word in listOf("重复两次", "重复上次", "重复式次", "重复几次", "不要三次"))
            assertNull(review(word, true).acoustic(three, null, false))
    }

    @Test fun wholeQuietCommandNeedsSupportAndStableBinding() {
        assertNull(QuietCommand.confirm("", "删除", matcher))
        assertNull(QuietCommand.confirm("清图", "删除", matcher))
        assertNull(QuietCommand.confirm("天空", "清空", matcher))
        assertNull(QuietCommand.confirm("删除", "清空", matcher))
        assertNull(QuietCommand.confirm("不要删除", "删除", matcher))
        assertNull(QuietCommand.confirm("再一个", "下一条", matcher))
        assertEquals("下一个", QuietCommand.confirm("再一个", "下一个", matcher)?.phrase)
        val proof = requireNotNull(QuietCommand.confirm("删除", "删除", matcher))
        assertTrue(proof.stillValid(matcher) { error("相同的命令不查询屏幕") })
        assertFalse(proof.stillValid(CommandMatcher.fromJson(json, listOf("删除" to "go_back"))) { true })
        val name = requireNotNull(QuietCommand.confirm("再一个", "下一个", matcher))
        assertFalse(name.stillValid(matcher) { it != "再一个" })
        assertTrue(name.stillValid(matcher) { true })
        for (word in listOf("退出", "锁屏", "重置", "点击四", "重复一次", "执行设置"))
            assertNull(QuietCommand.confirm(word, word, matcher))
    }

    @Test fun aMissedSegmentStillHasATwoDecodeLimitAndNoPlayback() {
        val clip = SoftSpeech.Clip(FloatArray(12000) { .04f }, 9000, normalVolume = true,
            recoveredOnset = true, lead = FloatArray(1600))
        for (answer in listOf("删除", "清空", "双击", "长按", "向右滑动", "下一个")) {
            val r = SpeechReview("", matcher, true, 0, emptySet(), null)
            var decodes = 0
            val result = r.inspect(clip, 0) { _, _ -> decodes++; answer }
            assertEquals(answer, result.proof?.phrase)
            assertEquals(if (answer == "向右滑动") 1 else 2, decodes)
            val conflicted = r.inspect(clip, 0) { _, _ -> if (++decodes == 3) answer else "别删除" }
            if (answer != "向右滑动") assertNull(conflicted.proof)
        }
        assertNull(clip.run { SoftSpeech.Clip(samples, 9000, true, true, true, lead) }.fullCheck())
    }

    @Test fun fragmentsCanOnlyVetoAndNeverDisplaceAnAlreadyCompleteQuietClip() {
        for ((tail, full) in listOf("是" to "同志", "图" to "删除", "一" to "关机", "八" to "重复八次")) {
            val r = review(tail)
            assertTrue(tail, r.checkFragment(false, true))
            assertFalse(tail, r.checkFragment(true, false))
            assertEquals(tail, SpeechReview.Choice.SKIP, r.vetoOnly(full))
            assertEquals(tail, SpeechReview.Choice.ORIGINAL, r.vetoOnly(tail))
        }
        assertEquals(SpeechReview.Choice.ORIGINAL, review("八").vetoOnly("点击八"))
        val screenshot = requireNotNull(matcher.matchFuzzy("图"))
        assertTrue(requireNotNull(review("图").fallbackCheck("中途")).contradicts(screenshot, matcher))
        assertFalse(requireNotNull(review("图").fallbackCheck("截图")).contradicts(screenshot, matcher))
        assertFalse(requireNotNull(review("图").fallbackCheck("中途")).contradicts(
            requireNotNull(matcher.literal("截图")), matcher))
        val pcm = FloatArray(16000) { if (it in 3000..3100 || it >= 6400) .1f else 0f }
        val window = SpeechWindow()
        window.push(pcm, true)
        val primary = pcm.copyOfRange(6400, 14500)
        assertArrayEquals(pcm.copyOfRange(1280, 14500),
            window.consume(6400, primary, false, checkFragment = true), 0f)
        assertNull(window.consume(6400, primary, false, checkFragment = true))
        window.reset()
        pcm.fill(0f, 0, 6400)
        window.push(pcm, true)
        assertNull(window.consume(6400, primary, false, checkFragment = true))
    }

    @Test fun directionAndEditRequireIndependentEvidence() {
        val right = review("生育活动")
        assertEquals(SpeechReview.Onset.MOTION, right.onset(false))
        assertEquals(SpeechReview.Choice.REVIEW, right.choose("向右滑动", true))
        assertNotEquals(SpeechReview.Choice.REVIEW, review("向左活动").choose("向右滑动", true))
        assertNull(right.onset(true))
        for (word in listOf("不删除", "不清空", "不点击", "不长按"))
            assertTrue(CommandMatcher.startsWithDenial(word))
        assertFalse(CommandMatcher.startsWithDenial("不会一次"))
        val pcm = FloatArray(16000) { if (it >= 6400) .08f else 0f }
        val copy = pcm.copyOfRange(6400, 16000)
        val window = SpeechWindow()
        window.push(pcm, true)
        assertEquals((5120 + copy.lastIndex).div(1.08f).toInt(),
            window.consume(6400, copy, true, onset = SpeechReview.Onset.DELETE)?.size)
        window.reset()
        pcm[6399] = .05f
        window.push(pcm, true)
        assertEquals(copy.size + 3840, window.consume(6400, copy, true, onset = SpeechReview.Onset.DELETE)?.size)
        assertArrayEquals(copy, pcm.copyOfRange(6400, 16000), 0f)
        window.reset()
        pcm[6399] = 0f
        window.push(pcm, true)
        val shorter = copy.copyOf(8352)
        assertEquals(shorter.size + 3840, window.consume(6400, shorter, true, onset = SpeechReview.Onset.DELETE)?.size)
    }

    @Test fun aTruncatedObjectOrNegativeClauseDoesNotLaunchAnAction() {
        assertNull(matcher.matchStrict("屏幕"))
        assertNull(matcher.matchFuzzy("屏幕"))
        assertEquals("go_home", matcher.matchStrict("前往主屏幕")?.action)
        assertEquals("take_screenshot", matcher.matchStrict("屏幕截图")?.action)
        assertEquals("go_back", CommandMatcher.fromJson(json, listOf("屏幕" to "go_back")).matchStrict("屏幕")?.action)
        for (word in listOf("点击二", "删除五个字")) {
            val r = review(word)
            assertTrue(word, r.checkFragment(true, false))
            assertEquals(SpeechReview.Choice.SKIP, r.vetoOnly("不要$word"))
            assertEquals(SpeechReview.Choice.ORIGINAL, r.vetoOnly(word))
        }
        assertEquals(SpeechReview.Choice.SKIP, review("第一个").choose("这是第一格"))
        assertEquals(SpeechReview.Choice.SKIP, review("收入").vetoOnly("清空输入"))
        assertEquals(SpeechReview.Choice.SKIP, review("输入").choose("空输入框"))
        assertEquals(SpeechReview.Choice.ORIGINAL, review("输入").choose("我要输入"))
        assertEquals(SpeechReview.Choice.REVIEW, review("在话中").chooseDecoded("向下滑动", true, true))
        assertNotEquals(SpeechReview.Choice.REVIEW, review("在话中").chooseDecoded("向下滑动", false, true))
    }

    @Test fun competingNumbersNeverRetargetTheTap() {
        val r = review("点击一期")
        assertEquals(SpeechReview.Onset.CHECK_DIGITS, r.onset(false))
        assertEquals(SpeechReview.Choice.SKIP, r.choose("点击七", true))
        assertEquals(SpeechReview.Choice.ORIGINAL, r.choose("点击十七", true))
        assertEquals(SpeechReview.Choice.SKIP, review("七九").choose("点击酒"))
        assertEquals(SpeechReview.Choice.SKIP, review("七十").choose("点击时"))
        for (word in listOf("点击七", "点击十七", "点击17", "点击七次", "点击下一条"))
            assertFalse(SpokenNumber.needsDigitCheck(word))
    }
}

package com.voicecontrol.app

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlin.math.abs

class SoftSpeechTest {
    private val production = sequenceOf("src/main/assets", "app/src/main/assets")
        .map { File(it, "commands.json") }.first { it.isFile }.readText()
    private val commands = CommandMatcher.fromJson(production)

    private class FastRoom(level: Int = 8, val numbered: Boolean = false) {
        val gain = RecognitionSensitivity.gain(level)
        var media = false
        val window = SoftSpeech(gain, RecognitionSensitivity.minSilence(level)) { media }
        val clips = mutableListOf<FloatArray>()
        fun feed(count: Int, level: Float, ready: Boolean = false, speaking: Boolean = false) {
            val samples = FloatArray(SoftSpeech.SLICE) { level * gain }
            repeat(count) { i ->
                window.offer(samples, level * gain, true, ready && i == count - 1) { speaking }
                    ?.let { clips.add(it.initial(numbered)) }
            }
        }
        fun start() { feed(30, .00004f); feed(20, .001f) }
    }

    @Test fun shortenReadOnlyForOrdinaryCommands() {
        assertEquals(320, SoftSpeech.readSize(true, false))
        for (grid in listOf(true, false)) assertEquals(1600, SoftSpeech.readSize(false, grid))
        assertEquals(1600, SoftSpeech.readSize(true, true))
        for (level in 1..8) with(FastRoom(level)) {
            start()
            feed(19, .00004f)
            assertTrue(clips.isEmpty())
            feed(1, .00004f)
            assertEquals(1, clips.size)
            feed(35, .00004f)
            assertEquals(1, clips.size)
        }
        for (level in 9..10) with(FastRoom(level)) {
            start()
            feed(25, .00004f)
            assertTrue(clips.isEmpty())
            feed(25, .00004f)
            assertEquals(1, clips.size)
        }
    }

    @Test fun numberedWeakVoiceKeepsAnAlreadyReceivedEndingWithoutWaitingAnotherFrame() {
        for (numbered in listOf(true, false)) with(FastRoom(numbered = numbered)) {
            start()
            feed(5, .00004f)
            feed(5, .00006f)
            feed(9, .00003f)
            assertTrue(clips.isEmpty())
            feed(1, .00003f)
            val result = clips.single()
            assertEquals((if (numbered) 6 else 5) * SoftSpeech.FRAME, result.size)
            assertEquals(if (numbered) .06f else .04f, result.last() / result.first(), .001f)
            feed(25, .00003f)
            assertEquals(1, clips.size)
        }
        with(FastRoom(numbered = true)) {
            start()
            feed(10, .00004f, ready = true)
            assertEquals(5 * SoftSpeech.FRAME, clips.single().size)
        }
    }

    @Test fun partialReadAndPrimaryEndpointDoNotDoubleOrMixSentences() {
        for (offset in 1..5) with(FastRoom()) {
            start()
            feed(20, .00004f, speaking = true)
            assertTrue(clips.isEmpty())
            feed(offset, .00004f, ready = true)
            feed(30, .00004f)
            assertEquals(1, clips.size)
            assertEquals(5 * SoftSpeech.FRAME, clips.single().size)
        }
        with(FastRoom()) {
            start()
            feed(2, .002f)
            window.reset()
            feed(40, .00004f)
            assertTrue(clips.isEmpty())
            start()
            media = true
            feed(30, .00004f)
            assertTrue(clips.isEmpty())
        }
    }

    @Test fun speechRestartingAtTheEndOfAQuietBlockIsNotCutOff() = with(FastRoom()) {
        start()
        feed(19, .00004f)
        feed(1, .000085f)
        assertTrue(clips.isEmpty())
        feed(10, .0006f)
        feed(20, .00004f)
        assertEquals(1, clips.size)
    }

    @Test fun quietBreathDoesNotSplitOneCommandOrRepeatFirstSyllable() = with(FastRoom()) {
        start()
        feed(15, .00004f)
        feed(10, .002f)
        feed(20, .00004f)
        val clip = clips.single()
        assertEquals(10 * SoftSpeech.FRAME, clip.size)
        assertEquals(clip[0] * 2f, clip[7 * SoftSpeech.FRAME], .00001f)
        assertTrue(clip[5 * SoftSpeech.FRAME] < clip[0] * .1f)
    }

    private class Room(level: Int = 8, playbackReview: Boolean = false) {
        private val gain = RecognitionSensitivity.gain(level)
        var media = false
        var checks = 0
        val window = SoftSpeech(gain, RecognitionSensitivity.minSilence(level),playbackReview) {
            checks++
            media
        }
        val results = mutableListOf<FloatArray>()
        fun frame(amplitude: Float, ready: Boolean = false, speaking: Boolean = false,
                  ordinary: Boolean = true) {
            val samples = FloatArray(SoftSpeech.FRAME) { if (it % 2 == 0) amplitude * gain else -amplitude * gain }
            val prior = samples.copyOf()
            window.offer(samples, amplitude * gain, ordinary, ready) { speaking }?.let { results.add(it.initial(false)) }
            assertArrayEquals("原始输入不能被改写", prior, samples, 0f)
        }
        fun pause(frames: Int = 12) = repeat(frames) { frame(.00006f) }
        fun quiet() = repeat(5) { frame(.001f) }
    }

    @Test fun playbackReviewNeedsAnActualPrimarySentence() {
        with(Room(playbackReview = true)) {
            media = true
            repeat(3) { pause(); quiet(); pause() }
            assertTrue(results.isEmpty())
        }
        with(Room(playbackReview = true)) {
            media = true
            pause(); quiet(); frame(.00006f,ready=true); pause()
            assertEquals(1,results.size)
        }
    }

    @Test fun firstLoudSyllableCannotBecomeRoomNoiseAndEraseTheRestOfTheSentence() {
        for (level in 1..10) with(Room(level)) {
            pause()
            frame(.005f)
            repeat(4) { frame(.00028f) }
            pause()
            val heard = results.single()
            assertEquals(6 * SoftSpeech.FRAME, heard.size)
            assertEquals(.00028f / .005f, heard[4 * SoftSpeech.FRAME] / heard[0], .00001f)
            repeat(4) { frame(.00028f) }
            pause()
            assertEquals(2, results.size)
        }
    }

    @Test fun primaryBoundaryKeepsOnlyOneFrameOfDecay() = with(Room()) {
        pause()
        for (rms in listOf(.00094f, .00032f, .00043f, .00049f, .000177f)) frame(rms)
        frame(.00006f, ready = true)
        pause()
        assertEquals(5 * SoftSpeech.FRAME, results.single().size)
    }

    @Test fun fastAndSlowSpeechKeepTheirGapsButNeverJoinTwoWholePhrases() {
        for (duration in listOf(2, 4, 9)) with(Room()) {
            pause()
            repeat(duration) { frame(.001f) }
            pause(2)
            repeat(duration) { frame(.0005f) }
            pause()
            quiet()
            pause()
            assertEquals(2, results.size)
            assertEquals((2 * duration + 3) * SoftSpeech.FRAME, results.first().size)
            assertEquals(6 * SoftSpeech.FRAME, results.last().size)
        }
    }

    @Test fun longerSilenceSettingsDoNotShortenTheUsablePhrase() {
        for (sensitivity in listOf(5, 8, 9, 10)) {
            with(Room(sensitivity)) {
                pause()
                repeat(22) { frame(.001f) }
                pause()
                assertEquals(1, results.size)
            }
            with(Room(sensitivity)) {
                pause()
                repeat(23) { frame(.001f) }
                pause()
                assertTrue(results.isEmpty())
            }
        }
    }

    @Test fun weakPhraseIsAvailableOnceAtEverySensitivity() {
        for (level in 1..10) with(Room(level)) {
            pause()
            quiet()
            pause()
            assertEquals("档位 $level", 1, results.size)
            val clip = results.single()
            assertEquals(6 * SoftSpeech.FRAME, clip.size)
            assertTrue(clip.first() > .001f * RecognitionSensitivity.gain(level))
            assertTrue(clip.all { abs(it) < 1f })
        }
        assertEquals(1f, RecognitionSensitivity.gain(5), 0f)
        assertEquals(.6f, RecognitionSensitivity.vadThreshold(5), 0f)
    }

    @Test fun inputOrderAndGapsArePreservedWithoutPrependingAnyFrame() = with(Room()) {
        pause()
        frame(.001f)
        frame(.002f)
        frame(0f)
        frame(.003f)
        frame(0f)
        frame(0f, ready = true)
        pause()
        val a = results.single()
        val n = SoftSpeech.FRAME
        assertEquals(5 * n, a.size)
        assertEquals(2f * a[0], a[n], .00001f)
        assertEquals(0f, a[2*n], 0f)
        assertEquals(3f * a[0], a[3*n], .00001f)
        assertEquals(0f, a[4*n], 0f)
    }

    @Test fun neverCompeteWithOngoingSpeechOrReissueTheSameClip() = with(Room()) {
        pause()
        quiet()
        repeat(7) { frame(0f, speaking = true) }
        assertTrue(results.isEmpty())
        frame(0f, ready = true)
        pause()
        frame(0f, ready = true)
        assertEquals(1, results.size)
        quiet()
        pause()
        assertEquals(2, results.size)
    }

    @Test fun playbackCannotCreateAnExtraCommandEvenAcrossTransitions() {
        for (start in 0..7) with(Room()) {
            pause()
            repeat(10) {
                media = it >= start
                frame(if (it < 5) .001f else 0f)
            }
            media = false
            pause()
            assertTrue("外放开始于第 $start 帧", results.isEmpty())
            quiet()
            pause()
            assertEquals(1, results.size)
        }
    }

    @Test fun mutedInputCallsAndRecorderChangesDiscardPartialSpeech() {
        for (switch in 0..2) with(Room()) {
            pause()
            quiet()
            when (switch) {
                0 -> window.reset()
                1 -> frame(0f, ordinary = false)
                else -> window.offer(FloatArray(1), 0f, true, false) { false }
            }
            pause()
            assertTrue(results.isEmpty())
        }
    }

    @Test fun skipClicksContinuousNoiseAndNormalSpeechWithoutPollingAtRest() = with(Room()) {
        pause(600)
        assertEquals(0, checks)
        frame(.003f)
        pause()
        repeat(6) { frame(.05f) }
        quiet()
        pause()
        repeat(50) { frame(.002f) }
        pause()
        assertTrue(results.isEmpty())
    }

    @Test fun eligibilityProtectsExistingShortcutsTextNumbersAndControls() {
        for (word in listOf("退出", "锁屏", "向左滑动", "向右滑动", "轻点", "输入", "点击评论",
            "执行设置", "直行设置", "显示数字", "第七格", "点击十五", "重复三次", "返回",
            "清空输入", "微信", "京东", "开始录制", "单步精准手势", "不要锁屏", "别清空")) {
            assertFalse(word, SoftCommand.mayReview(word, commands))
        }
        for (word in listOf("", "平", "作品", "嗯", "滑动")) {
            assertTrue(word, SoftCommand.mayReview(word, commands))
        }
        val bound = CommandMatcher.fromJson(production, listOf("作品" to "go_home"))
        assertFalse(SoftCommand.mayReview("作品", bound))
    }

    @Test fun rescuedSpeechMustBeAnEntireCommandWithNoFuzzyMatch() {
        for (word in listOf("锁屏", "熄屏", "向左滑动", "向右滑动", "返回", "轻点", "显示数字", "退出")) {
            assertTrue(word, SoftCommand.accept(word, commands))
        }
        for (word in listOf("锁平", "平", "所屏", "作品", "向又滑动", "不要返回", "我不想锁屏",
            "别清空", "打开微信", "经点", "轻点轻点", "点击一下", "删除", "清空", "点击九",
            "退出网格", "执行设置", "直行设置", "嗯", "")) {
            assertFalse(word, SoftCommand.accept(word, commands))
        }
    }

    @Test fun recoveryPreservesDirectionsAndNeverGuessesDestructiveEdits() {
        for (word in listOf("向上清扫","向下清扫","向左清扫","向右清扫","向右摇椅","光标向左","光标向右"))
            assertTrue(word, SoftCommand.accept(word, commands))
        for (word in listOf("向又滑动","往又滑","清扫","向右清扫了","清空","长安","星空","别星空"))
            assertFalse(word, SoftCommand.accept(word, commands))
        for (word in listOf("别星空", "星空"))
            assertTrue(commands.unsafeEditGuess(word, requireNotNull(commands.matchFuzzy(word))))
        for (word in listOf("清空","回删","删除"))
            assertFalse(commands.unsafeEditGuess(word, requireNotNull(commands.matchExact(word))))
        assertNull(CommandRouting.extractRepeatCount("等会再来一趟"))
        assertNull(commands.matchFuzzy("点"))
        assertEquals("经点", SoftCommand.recover("点", commands) { "经点" })
        assertEquals("清点", SoftCommand.recover("点", commands) { "清点" })
        for (review in listOf("点", "别点", "点一下", "点击", "京东", "几点", "八点", "长点")) {
            assertNull(review, SoftCommand.recover("点", commands) { review })
        }
        assertNull(SoftCommand.recover("", commands) { "经点" })
        val bound = CommandMatcher.fromJson(production, listOf("经点" to "go_home"))
        assertNull(SoftCommand.recover("点", bound) { "经点" })
        assertEquals("tap", requireNotNull(commands.matchStrict("轻点")).action)
        assertEquals(4, CommandRouting.extractRepeatCount("重复四节"))
        assertEquals(10, CommandRouting.extractRepeatCount("重复十字"))
        assertEquals(26, CommandRouting.extractTapNumber("点击二十二十六"))
        assertNull(CommandRouting.extractBareNumber("一二十三"))
        assertNull(CommandRouting.extractRepeatCount("不要再来一次"))
        assertEquals(2, CommandRouting.extractRepeatCount("再来两次！"))
    }

    @Test fun extraPassRunsAtMostOnceAndFailureKeepsTheOriginal() {
        var calls = 0
        fun decide(original: String, extra: String): String =
            SoftCommand.recover(original, commands) { calls++; extra } ?: original
        assertEquals("退出", decide("退出", "锁屏"))
        assertEquals("向左滑动", decide("向左滑动", "向右滑动"))
        assertEquals("执行设置", decide("执行设置", "轻点"))
        assertEquals("点击评论", decide("点击评论", "返回"))
        assertEquals(0, calls)
        assertEquals("锁屏", decide("平", "锁 屏"))
        assertEquals("向左滑动", decide("", "向左滑动"))
        assertEquals("作品", decide("作品", "作屏"))
        assertEquals(3, calls)
        assertNull(SoftCommand.recover("平", commands) { error("optional detector unavailable") })
    }

    @Test fun clearNegationsDoNotTriggerAnEmbeddedCommand() {
        val fuzzyHide = requireNotNull(commands.matchFuzzy("别清楚"))
        for (negative in listOf("别清楚", "先别清楚", "请别清楚", "我不想清楚", "不要清楚"))
            assertTrue(negative, commands.negatesAction(negative, fuzzyHide))
        for (ordinary in listOf("请清楚", "别的页面", "清楚"))
            assertFalse(ordinary, commands.negatesAction(ordinary, fuzzyHide))
        val screen = requireNotNull(commands.matchFuzzy("别个屏"))
        assertEquals("take_screenshot", screen.action)
        assertFalse(commands.negatesAction("别个屏", screen))
        assertTrue(commands.negatesAction("别截个屏", screen))
        assertTrue(commands.negatesAction("别截屏", screen))
        for (word in listOf("我不想锁屏", "不要静音", "别清空", "请不要删除", "先别放大了",
            "刚才那个不是播放", "不用帮我锁屏", "请勿锁屏", "要返回", "要静音", "别闭网格")) {
            assertTrue(word, commands.negatesAction(word, requireNotNull(commands.matchStrict(word))))
        }
        for (word in listOf("锁屏", "请锁屏", "不要紧，锁屏", "别的页面，请锁屏", "请帮我清空",
            "我不想退出", "现在返回", "我要返回", "打开控制中心")) {
            assertFalse(word, commands.negatesAction(word, requireNotNull(commands.matchStrict(word))))
        }
        val bound = CommandMatcher.fromJson(production, listOf("不要锁屏" to "go_home"))
        assertFalse(bound.negatesAction("不要锁屏", requireNotNull(bound.matchStrict("不要锁屏"))))
    }
}

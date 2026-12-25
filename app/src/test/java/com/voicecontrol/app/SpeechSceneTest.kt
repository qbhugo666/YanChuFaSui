package com.voicecontrol.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SpeechSceneTest {
    private val words = sequenceOf("src/main/assets", "app/src/main/assets")
        .map { File(it, "commands.json") }.first { it.isFile }.readText()
    private val commands = CommandMatcher.fromJson(words)
    private val page = Any()
    private val motion = MotionRepeat.after("swipe_up", 0, page)
    private val targets = NumberReviewContext.Snapshot(8, "app", listOf("a", "b", "c"), setOf(3))
    private val scene = SpeechScene(targets, null, page, motion, 200)
    private val ordinary = SpeechScene(null, null, page, null, 200)
    private val clip = SoftSpeech.Clip(FloatArray(12000), 8000, false)

    @Test fun onlyQuietSpeechWithNoPrimarySegmentGetsOneBoundedRecheck() {
        val samples = FloatArray(12000) { if (it % 2 == 0) .06f else -.06f }
        val original = samples.copyOf()
        val quiet = SoftSpeech.Clip(samples, 8000, false)
        val check = scene.review("", commands, false)
        fun afterMiss(review: SpeechReview, word: String): String? {
            var calls = 0
            val heard = review.listen(quiet) { audio, _ ->
                when (++calls) {
                    1 -> null
                    2 -> {
                        assertEquals(samples.size, audio.size)
                        assertTrue(audio.all { kotlin.math.abs(it) <= .25001f })
                        assertEquals(-.25f, audio[1], .00001f)
                        word
                    }
                    else -> error("unexpected third pass")
                }
            }
            assertArrayEquals(original, samples, 0f)
            return heard
        }
        for (word in listOf("再来一次", "重复三遍", "向左滑动", "控制中心"))
            assertEquals(word, word, afterMiss(check, word))
        for (word in listOf("我以前", "不要重复一次", "再来一", "再来一次吗", "清空输入", "锁屏",
            "点击二", "长按二", "电机二", "增加三", "退出", "执行设置", "输入"))
            assertNull(word, afterMiss(check, word))
        assertNull(afterMiss(ordinary.review("", commands, false), "重复一次"))
        assertNull(afterMiss(scene.review("我以前", commands, false), "重复一次"))
        assertNull(afterMiss(SpeechScene(null, VoiceGrid.Page(), page, motion, 0)
            .review("", commands, false), "向左滑动"))
        for (x in listOf(.0f, .001f, .15f, Float.NaN))
            assertNull(SoftSpeech.Clip(FloatArray(12000) { x }, 8000, false).quietCheck())
        assertNull(SoftSpeech.Clip(samples, 8000, true).quietCheck())
        assertNull(SoftSpeech.Clip(samples, samples.size, false).quietCheck())
    }

    @Test fun omittedGridVerbCanVetoSubdivisionButNeverCauseATap() {
        val grid = SpeechScene(null, VoiceGrid.Page(), page, null, 0)
        val source = SoftSpeech.Clip(FloatArray(16000), 16000, false)
        for (first in listOf("第二格", "第二个", "第八格")) {
            val review = grid.review(first, commands, false)
            for (prefix in listOf("点击", "长按", "按住", "不要点击")) {
                val heard = review.listen(source, 9000) { _, _ -> prefix + first }
                assertEquals(SpeechReview.Choice.SKIP, review.choose(requireNotNull(heard)))
            }
            assertEquals(SpeechReview.Choice.ORIGINAL, review.choose(first))
            assertEquals(SpeechReview.Choice.ORIGINAL, review.choose("第二个"))
            assertNull(review.listen(source, 15500) { _, _ -> error("complete ordinal should not wait") })
            assertNull(review.listen(source, 0) { _, _ -> error("missing primary must not trigger") })
        }
    }

    @Test fun conversationalOrdinalsDoNotOverridePageLabelsOrNamedButtons() {
        val ctx = CommandRouting.UtteranceContext(false, true, true, 3)
        fun plan(text: String) = CommandRouting.planCommand(text, ctx, commands)
        for (phrase in listOf("第二个问题", "这是第二个", "第 2 号选手", "第二个还有吗"))
            assertEquals(phrase, CommandRouting.Decision.IgnoreNumber, plan(phrase))
        for (phrase in listOf("第二个", "点击第二个", "点积第二个", "电机第二个"))
            assertEquals(phrase, 2, (plan(phrase) as? CommandRouting.Decision.TapNumber)?.number)
        assertEquals(CommandRouting.Decision.TapText("第二个问题"), plan("点击第二个问题"))
        assertEquals(CommandRouting.Decision.LongPressText("第二个问题"), plan("长按第二个问题"))
    }

    @Test fun allowTheLongerClipToCancelButNotReverseAShortenedInstruction() {
        val longer = SoftSpeech.Clip(FloatArray(16000), 16000, false)
        val check = ordinary.review("向下滑动", commands, false)
        for (full in listOf("不要向下滑动", "别向下滑动", "要向下滑动", "也向下滑动")) {
            val heard = check.listen(longer, 9000) { _, _ -> full }
            assertEquals(full, SpeechReview.Choice.SKIP, check.choose(requireNotNull(heard)))
        }
        assertEquals(SpeechReview.Choice.ORIGINAL, check.choose("我要向下滑动"))
        assertNull(check.listen(longer, 15500) { _, _ -> error("complete instruction") })
        val personal = CommandMatcher.fromJson(words, listOf("也向下滑动" to "swipe_down"))
        assertFalse(personal.negatesAction("也向下滑动", requireNotNull(personal.literal("也向下滑动"))))
        assertTrue(commands.negatesAction("不要打开控制中心",
            requireNotNull(commands.matchStrict("不要打开控制中心"))))
    }

    @Test fun mentioningSoundIsNotPermissionToMute() {
        val mute = requireNotNull(commands.literal("声音关掉"))
        assertTrue(commands.lacksVolumeEvidence("声音好小", mute.copy(method = "pinyin_fuzzy")))
        assertFalse(commands.lacksVolumeEvidence("声音关掉", mute))
        assertFalse(commands.lacksVolumeEvidence("声音关调", mute.copy(method = "pinyin_fuzzy")))
    }

    private fun allows(text: String, current: Any? = page, live: NumberReviewContext.Snapshot? = targets,
                       latest: Boolean = true, now: Long = 201, last: String? = "swipe_up",
                       running: Boolean = false) =
        scene.permits(text, null, live, current, latest, now, motion, last, running)

    @Test fun neverUseOldNumbersOrSlidersOnANewPage() {
        for (word in listOf("点击二", "长按二", "增加三", "降低三")) {
            assertTrue(word, allows(word))
            assertFalse(word, allows(word, latest = false))
            assertFalse(word, allows(word, current = Any()))
            assertFalse(word, allows(word, live = null))
            assertFalse(word, allows(word, live = targets.copy(targets = listOf("b", "a", "c"))))
            assertFalse(word, allows(word, live = targets.copy(sliderNumbers = emptySet())))
        }
        assertFalse(allows("向上滑动", current = Any()))
        assertTrue(allows("退出", current = Any()))
    }

    @Test fun repeatRequiresSamePageActionAndUtterance() {
        assertTrue(allows("重复一次"))
        assertFalse(allows("重复一次", current = Any()))
        assertFalse(allows("重复一次", now = 15001))
        assertFalse(allows("重复一次", last = "tap"))
        assertFalse(allows("重复一次", running = true))
        assertFalse(allows("重复一次", latest = false))
    }

    @Test fun replacingGridWithSameShapeStillInvalidatesSelection() {
        val grid = VoiceGrid.Page()
        val heard = SpeechScene(null, grid, page, motion, 200)
        fun allowed(current: VoiceGrid.Page?) =
            heard.permits("第二格", current, null, page, true, 201, motion, "swipe_up", false)
        assertTrue(allowed(grid))
        assertFalse(allowed(grid.copy()))
        assertFalse(allowed(null))
        val review = heard.review("", commands, false)
        var calls = 0
        review.listen(clip) { _, _ -> calls++; "控制中" }
        assertEquals(1, calls)
    }

    @Test fun onlyRecheckAnUnfinishedUtteranceAndNeverGenerateTheMissingSyllable() {
        val check = ordinary.review("", commands, false)
        for (phrase in listOf("控制中心", "下拉控制", "关闭网格", "摇上去")) {
            val partial = phrase.dropLast(1)
            val sizes = mutableListOf<Int>()
            val heard = check.listen(clip) { samples, _ ->
                sizes.add(samples.size)
                if (sizes.size == 1) partial else phrase
            }
            assertEquals(phrase, heard)
            assertEquals(listOf(8000, 12000), sizes)
            assertEquals(SpeechReview.Choice.REVIEW, check.choose(heard!!))
            for (inconsistent in listOf("向左滑动", "轻点", "我以前", "控制", "", "不要$phrase")) {
                assertEquals(partial, check.listen(clip) { samples, _ ->
                    if (samples.size == 8000) partial else inconsistent
                })
            }
        }
        var calls = 0
        assertEquals("格子", check.listen(clip) { _, _ -> calls++; "格子" })
        assertEquals(1, calls)
        assertNull(check.listen(clip) { _, _ -> calls++; null })
        assertEquals(2, calls)
    }

    @Test fun repeatEndingCannotChangeCountOrGuessFromConversation() {
        val review = scene.review("", commands, false)
        for (partial in listOf("重复一", "再来两", "重复三", "再来十")) {
            for (end in listOf("次", "遍", "碗", "个", "次吗", "次机会")) {
                val heard = review.listen(clip) { samples, _ ->
                    if (samples.size == 9600) partial else partial + end
                }
                assertEquals(if (end == "次" || end == "遍") partial + end else partial, heard)
            }
        }
        for (fragment in listOf("再来三", "我以前", "不要重复一", "别再来一", "再来", "重复")) {
            assertEquals(fragment, review.listen(clip) { samples, _ ->
                if (samples.size == 9600) fragment else "再来一次"
            })
        }
        var calls = 0
        ordinary.review("", commands, false).listen(clip) { _, _ -> calls++; "再来一" }
        assertEquals(1, calls)
    }

    @Test fun noThirdDecodeNoCustomOrDestructiveCompletion() {
        val custom = CommandMatcher.fromJson(words, listOf("控制中心" to "go_home"))
        val normalClip = SoftSpeech.Clip(FloatArray(8000), 8000, false)
        for ((review, input) in listOf(
            ordinary.review("", commands, false) to normalClip,
            ordinary.review("中", commands, false) to clip,
            ordinary.review("", custom, false) to clip,
        )) {
            var calls = 0
            review.listen(input) { _, _ -> calls++; "控制中" }
            assertTrue(calls <= 1)
        }
        val check = ordinary.review("", commands, false)
        for (word in listOf("清空输入框", "删一个字", "锁上手机", "退出会话", "轻点两下")) {
            val fragment = word.dropLast(1)
            assertEquals(fragment, check.listen(clip) { samples, _ ->
                if (samples.size == 8000) fragment else word
            })
        }
    }
}

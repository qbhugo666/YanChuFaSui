package com.voicecontrol.app

import com.voicecontrol.app.CommandAcoustics.Word
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class CommandAcousticsTest {
    private val matcher = CommandMatcher.fromJson(sequenceOf("src/main/assets", "app/src/main/assets")
        .map { File(it, "commands.json") }.first { it.isFile }.readText())
    private fun review(heard: String, motion: Boolean = false, reminder: Boolean = false) =
        SpeechReview(heard, matcher, false, 0, emptySet(), null, motion, reminder)

    private fun sample(hz: Double = 440.0, volume: Double = .25) =
        FloatArray(9600) { (volume * sin(2.0 * PI * hz * it / 16000)).toFloat() }

    private fun encode(vararg entries: Pair<String, FloatArray>): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeInt(CommandAcoustics.MAGIC)
            data.writeByte(entries.size)
            for ((word, pcm) in entries) {
                val features = requireNotNull(CommandAcoustics.describe(pcm))
                data.writeUTF(word)
                data.writeByte(features.size / 24)
                data.write(features)
            }
        }
        val body = out.toByteArray()
        return body + MessageDigest.getInstance("SHA-256").digest(body)
    }

    @Test fun invalidOrUnrelatedSamplesCannotGrantAnAction() {
        val data = encode("DOUBLE" to sample(), "RESET" to sample(3200.0))
        val profile = requireNotNull(CommandAcoustics.decode(data))
        assertTrue(profile.confirms(Word.DOUBLE, sample(volume = .016)))
        assertFalse(profile.confirms(Word.RESET, sample()))
        assertFalse(profile.confirms(Word.DOUBLE, FloatArray(9600)))
        assertFalse(profile.confirms(Word.DOUBLE, sample().apply { this[330] = Float.NaN }))
        assertNull(CommandAcoustics.decode(data.copyOf(data.size - 1)))
        assertNull(CommandAcoustics.decode(data.copyOf().apply { this[12] = 0 }))
        assertNull(CommandAcoustics.decode(encode("OTHER" to sample())))
        assertNull(CommandAcoustics.decode(encode("CLEAR" to sample(), "CLEAR" to sample())))
        assertNull(CommandAcoustics.decode(ByteArray(100_000)))
    }

    @Test fun textAloneCannotResetClearDoubleTapOrChangeCounts() {
        val single = requireNotNull(CommandAcoustics.decode(encode("CLEAR" to sample())))
        assertFalse(single.confirms(Word.CLEAR, sample()))
        assertNull(review("天空").referenceCandidate(true))
        assertNull(review("天空").verifyReference(single, sample(), false, "天空"))
        assertNull(review("同志").referenceCandidate(false))
        val reset = review("同志", reminder = true)
        assertEquals(Word.RESET, reset.referenceCandidate(false))
        assertNull(reset.verifyReference(null, sample(), false, "同志"))
        val profile = requireNotNull(CommandAcoustics.decode(encode("RESET" to sample())))
        assertEquals(Word.RESET, reset.verifyReference(profile, sample(), false, "同志"))
        assertNull(reset.verifyReference(profile, sample(), false, "退出"))
        assertNull(review("关机").verifyReference(profile, sample(), false, "关机"))
        assertNull(review("装机").verifyReference(null, sample(), false, null))
        assertNull(review("不会一次").referenceCandidate(false))
        val once = review("不会一次", motion = true)
        val counts = requireNotNull(CommandAcoustics.decode(encode("ONCE" to sample())))
        assertNull(once.verifyReference(counts, sample(), false, "重复两次"))
        assertNull(once.verifyReference(counts, sample(), false, "不会一次"))
        assertNull(review("不重复三次", motion = true).referenceCandidate(false))
        assertEquals(SpeechReview.Choice.ORIGINAL, once.choose("重复一次", true))
    }

    @Test fun audioOwnershipEndsAtConsumptionAndModeChanges() {
        val ring = SpeechWindow()
        val pcm = sample()
        ring.push(pcm, true)
        assertTrue(ring.owns(0, pcm))
        assertFalse(ring.owns(1, pcm))
        assertFalse(ring.owns(0, pcm.copyOf().apply { this[400] += .01f }))
        ring.consume(0, pcm, false)
        assertFalse(ring.owns(0, pcm))
        ring.push(pcm, true)
        ring.push(FloatArray(20), false)
        assertFalse(ring.owns(pcm.size, pcm))
    }

    @Test fun editAndHoldReviewsNeedTheirOwnEvidence() {
        val single = requireNotNull(CommandAcoustics.decode(encode("DELETE" to sample())))
        val delete = review("深出")
        assertEquals(Word.DELETE, delete.referenceCandidate(false))
        assertNull(delete.referenceCandidate(true))
        assertNull(delete.verifyReference(single, sample(), false, "深处"))
        assertNull(review("清除").referenceCandidate(false))
        for (other in listOf("关注", "备注", "存储", "删除", "删除记录", "截图", "别删除", "没出")) {
            assertNull(other, review(other).referenceCandidate(false))
        }
        assertNull(review("别删除").referenceCandidate(false))
        assertEquals(SpeechReview.Choice.SKIP, review("清除").choose("删除", true))
        val field = review("监空输入框")
        assertEquals(SpeechReview.Onset.CLEAR_FIELD, field.onset(false))
        assertEquals(SpeechReview.Choice.REVIEW, field.choose("清空输入框", true))
        assertEquals(SpeechReview.Choice.ORIGINAL, field.choose("清空", true))
        assertEquals(SpeechReview.Choice.ORIGINAL, field.choose("清空出入框", true))
        assertNull(field.onset(true))
        val press = review("嗯恩")
        assertEquals(SpeechReview.Onset.HOLD_NASAL, press.onset(false))
        assertEquals(SpeechReview.Choice.ORIGINAL, press.choose("长恩", true))
        assertEquals(SpeechReview.Choice.REVIEW, press.choose("长按", true))
        assertNull(review("长按").onset(false))
        assertNull(review("删除").onset(false))
    }

    @Test fun repeatedMissesDoNotTriggerExitAndTheExistingEscapeStillWorks() {
        val attempts = ExitAttempts()
        repeat(4) {
            assertEquals(0, attempts.record("exit_session", "同志", 1))
            assertEquals(0, attempts.record("lock_screen", "推除", 2))
            assertEquals(0, attempts.record("exit_session", "别退出", 3))
        }
        assertEquals(1, attempts.record("exit_session", "推除", 4))
        assertEquals(2, attempts.record("exit_session", "走出", 50))
        assertEquals(3, attempts.record("exit_session", "走出", 70))
        assertEquals(1, attempts.record("exit_session", "走出", 80))
        assertEquals(1, attempts.record("exit_session", "走出", 30081))
        attempts.clear()
        assertEquals(1, attempts.record("exit_session", "走出", 30082))
    }

    @Test fun anObjectOrOneSyllableIsNotPermissionToLockTapOrNavigate() {
        for (word in listOf("手机", "会话")) {
            assertNull(word, matcher.matchStrict(word))
            assertNotEquals(word, "double_tap", matcher.matchFuzzy(word)?.action)
        }
        assertEquals("double_tap", matcher.matchFuzzy("撞击")?.action)
        for (heard in listOf("反围", "反碗")) assertEquals("go_back", matcher.matchFuzzy(heard)?.action)
        assertNull(matcher.matchFuzzy("同志们"))
        assertNull(matcher.matchFuzzy("烦闷"))
        for ((word, action) in listOf("锁屏" to "lock_screen", "锁上手机" to "lock_screen",
            "退出" to "exit_session", "双击" to "double_tap", "双机" to "double_tap",
            "返回" to "go_back", "后退" to "go_back", "通知栏" to "show_notifications")) {
            assertEquals(word, action, matcher.matchStrict(word)?.action)
        }
        val custom = CommandMatcher.fromJson(sequenceOf("src/main/assets", "app/src/main/assets")
            .map { File(it, "commands.json") }.first { it.isFile }.readText(), listOf("手机" to "go_home"))
        assertEquals("go_home", custom.matchStrict("手机")?.action)
    }
}

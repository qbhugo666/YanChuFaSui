package com.voicecontrol.app

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class SpeechFillerTest {
    private fun tone(pitch: Double, level: Float, envelope: Boolean): FloatArray = FloatArray(9600) { i ->
        val t = i / 16000.0
        val amplitude = if (envelope) sin(PI * t / .6) else 1.0
        (level * amplitude * (sin(2 * PI * pitch * t) + .3 * sin(4 * PI * pitch * t))).toFloat()
    }

    @Test fun onlyIsolatedInterjectionsCanBeRejected() {
        val silence = FloatArray(8000)
        for (text in listOf("嗯", "嗯……", "嗯嗯嗯嗯", "嗯，啊。", "喂", "喂喂", "呃", "啊"))
            assertTrue(text, SpeechFiller.reject(text, silence))
        for (text in listOf("嗯知道了", "嗯，我知道了", "喂，你好", "好啊", "啊？好", "嗯2", "点击",
            "电机二", "听写", "退出", "不", "好", "长按", "文案", "继续", "联系人", "。"))
            assertFalse(text, SpeechFiller.reject(text, silence))
    }

    @Test fun fanHissAndBriefSpikesAreNotASpokenReply() {
        val random = Random(3108)
        for (level in listOf(.0003f, .001f, .03f, .2f)) {
            for (pitch in listOf(90.0, 170.0, 260.0))
                assertTrue(SpeechFiller.reject("嗯", tone(pitch, level, false)))
            val air = FloatArray(9600) { i -> random.nextFloat() * level *
                if (i in 1000..6900) 1f else .01f }
            // 模拟经过高通的风噪，移除直流分量。
            for (i in air.lastIndex downTo 1) air[i] -= air[i - 1]
            assertTrue(SpeechFiller.reject("嗯啊", air))
            assertTrue(SpeechFiller.reject("喂", FloatArray(8800) { if (it == 3200) level else 0f }))
        }
        assertTrue(SpeechFiller.reject("嗯", floatArrayOf()))
        assertTrue(SpeechFiller.reject("喂", FloatArray(3200) { Float.NaN }))
    }

    @Test fun doNotLoseAQuietButDistinctVoicedReply() {
        for (level in listOf(.0003f, .001f, .03f, .2f)) {
            for (pitch in listOf(82.0, 125.0, 190.0, 235.0, 315.0)) {
                val reply = tone(pitch, level, true)
                val untouched = reply.copyOf()
                assertFalse("pitch=$pitch level=$level", SpeechFiller.reject("嗯", reply))
                assertArrayEquals(untouched, reply, 0f)
            }
        }
    }
}

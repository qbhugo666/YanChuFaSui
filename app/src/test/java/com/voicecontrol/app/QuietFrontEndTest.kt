package com.voicecontrol.app

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class QuietFrontEndTest {
    private class Room(level: Int = 5) {
        var playing = false
        val gain = RecognitionSensitivity.gain(level)
        val tracker = SoftSpeech(gain, RecognitionSensitivity.minSilence(level), true) { playing }
        val clips = mutableListOf<SoftSpeech.Clip>()
        fun frame(level: Float, primary: Boolean = false, dc: Boolean = false) {
            val x = FloatArray(SoftSpeech.SLICE) {
                level * gain * if (dc) 1f else sin(2 * PI * it / 80).toFloat()
            }
            val rms = sqrt(x.sumOf { (it * it).toDouble() } / x.size).toFloat()
            repeat(5) { i ->
                tracker.offer(x, rms, ordinary = true, primaryReady = primary && i == 4) { false }
                    ?.let(clips::add)
            }
        }
        fun quiet() = repeat(12) { frame(.00005f) }
        fun phrase(peak: Float = .032f) {
            for (part in listOf(.02f, .03f, .76f, 1f, .5f, .03f, .68f, .9f, .1f)) frame(peak * part)
        }
    }

    @Test fun missedVadCanStillDeliverOneVoicedShortCommandWithoutChangingPrimarySamples() {
        for (level in listOf(5, 8)) with(Room(level)) {
            quiet()
            phrase()
            repeat(3) { frame(.00005f) }
            assertTrue(clips.isEmpty())
            frame(.00005f)
            quiet()
            val clip = clips.single()
            assertTrue(clip.recoveredOnset)
            assertTrue(clip.normalVolume)
            val audio = requireNotNull(clip.fullCheck())
            assertEquals(clip.samples.size + SoftSpeech.FRAME, audio.size)
            assertEquals(.25f, audio.maxOf(::abs), .00001f)
            assertEquals(.25f * .00005f / .032f, audio[20], .000001f)
            assertEquals(.25f * .02f, audio[SoftSpeech.FRAME + 20], .000001f)
            assertNull(clip.quietCheck())
        }
    }

    @Test fun lowVolumeKeepsTheOldInitialClipAndOnlyRescansAnAdjacentBlock() = with(Room()) {
        quiet()
        repeat(4) { frame(.0015f) }
        quiet()
        val first = clips.single()
        assertFalse(first.recoveredOnset)
        assertEquals(5 * SoftSpeech.FRAME, first.initial(false).size)
        assertEquals(6 * SoftSpeech.FRAME, first.initial(true).size)
        val original = first.samples.copyOf()
        val complete = requireNotNull(first.fullCheck())
        assertEquals(first.samples.size + SoftSpeech.FRAME, complete.size)
        assertEquals(complete[SoftSpeech.FRAME + 20] / 30, complete[20], .00001f)
        assertArrayEquals(original, first.samples, 0f)
        assertEquals(first.samples.size, requireNotNull(first.quietCheck()).size)
        repeat(5) { frame(.0015f) }
        frame(.00005f, primary = true)
        quiet()
        assertEquals(2, clips.size)
        assertNull(clips.last().fullCheck())
        assertNull(clips.last().lead)
    }

    @Test fun aBreathIsNotAnotherSyllableAndACompletedCommandDoesNotMuteTheNext() = with(Room()) {
        quiet()
        repeat(3) { frame(.0003f) }
        repeat(3) { frame(.00005f) }
        repeat(2) { frame(.001f) }
        phrase()
        repeat(5) { frame(.00005f) }
        phrase()
        quiet()
        assertEquals(2, clips.size)
        assertTrue(clips.all { it.recoveredOnset })
        assertTrue(clips.first().samples.size > clips.last().samples.size)
    }

    @Test fun noCandidateCanCrossARecorderModeOrPlaybackChange() {
        for (change in 0..3) with(Room()) {
            quiet()
            if (change == 0) {
                tracker.reset()
                frame(.027f) // 重启后立即开口，前一次收音的安静帧不可再用。
            }
            phrase()
            when (change) {
                1 -> { tracker.allowRecovery = false; tracker.allowRecovery = true }
                2 -> { playing = true; frame(.00005f); playing = false }
                3 -> tracker.reset()
            }
            quiet()
            assertTrue("change $change", clips.isEmpty())
            phrase()
            quiet()
            assertTrue(clips.single().recoveredOnset)
        }
    }

    @Test fun noRecoveryForPulsesUnvoicedNoiseGridOrLoudSpeech() {
        for (case in 0..4) with(Room()) {
            quiet()
            when (case) {
                0 -> frame(.032f)
                1 -> repeat(7) { frame(.02f, dc = true) }
                2 -> phrase(.08f)
                3 -> repeat(25) { frame(.03f) }
                4 -> {
                    repeat(21) {
                        val amp = if (it in 5..11) .03f else .00005f
                        val x = FloatArray(SoftSpeech.FRAME) { amp * sin(2 * PI * it / 80).toFloat() }
                        assertNull(tracker.offer(x, amp / sqrt(2f), true, false) { false })
                    }
                }
            }
            quiet()
            assertTrue("case $case", clips.isEmpty())
        }
        val body = FloatArray(4_000) { .018f }
        val lead = FloatArray(SoftSpeech.FRAME)
        assertNull(SoftSpeech.Clip(body, 3_000, false, playback = true, lead = lead).fullCheck())
        assertNull(SoftSpeech.Clip(body, 3_000, false, lead = FloatArray(10)).fullCheck())
        lead[0] = Float.NaN
        assertNull(SoftSpeech.Clip(body, 3_000, false, lead = lead).fullCheck())
    }
}

package com.voicecontrol.app

import org.junit.Assert.*
import org.junit.Test

class EndpointInputTest {
    // 一次触发序列为一帧强音和若干对「极轻底噪、完全静音」。与生产常量分开，固定边界。
    private val drops = 4
    private val windowFrames = 100
    private val triggerFrame = 2 * drops
    private val quiet = FloatArray(SoftSpeech.SLICE) { (it % 9 - 4) / 32768f }
    private val blank = FloatArray(SoftSpeech.SLICE)
    private val clear = FloatArray(SoftSpeech.SLICE) { if (it % 2 == 0) .03f else -.03f }
    private fun drop(input: EndpointInput, sample: FloatArray = blank): FloatArray {
        assertSame(quiet, input.detectorFrame(quiet, true))
        return input.detectorFrame(sample, true)
    }

    @Test fun repeatedGatingRequiredAndOnlyCompletelySilentFramesCanChange() {
        for (level in 1..10) {
            val input = EndpointInput(level) { false }
            repeat(100) { assertSame(blank, input.detectorFrame(blank, true)) }
            assertSame(clear, input.detectorFrame(clear, true))
            repeat(drops - 1) { assertSame(blank, drop(input)) }
            val vad = drop(input)
            if (level <= 8) assertTrue(vad.all { it == 1f / 32768f }) else assertSame(blank, vad)
            val weak = blank.copyOf().also { it[it.lastIndex] = -1f / 32768f }
            assertSame(weak, input.detectorFrame(weak, true))
            assertEquals(-1f / 32768f, weak.last())
            assertTrue(blank.all { it == 0f })
        }
    }

    @Test fun sparseMutesAndPausesBetweenLoudWordsDoNotActivateIt() {
        val input = EndpointInput(8) { false }
        repeat(8) {
            assertSame(clear, input.detectorFrame(clear, true))
            assertSame(blank, input.detectorFrame(blank, true))
        }
        repeat(drops + 1) {
            input.detectorFrame(clear, true)
            assertSame(blank, drop(input))
            repeat(50) { input.detectorFrame(blank, true) }
        }
    }

    @Test fun noiseCanFadeToOnePcmStepBeforeReachingDigitalSilence() {
        val input = EndpointInput(5) { false }
        val fading = FloatArray(blank.size) { 1f / 32768f }
        input.detectorFrame(clear, true)
        repeat(drops) { index ->
            assertSame(quiet, input.detectorFrame(quiet, true))
            assertSame(fading, input.detectorFrame(fading, true))
            val frame = input.detectorFrame(blank, true)
            if (index == drops - 1) assertNotSame(blank, frame) else assertSame(blank, frame)
        }
    }

    @Test fun repeatedGapsAloneCannotChangeTheOnsetOfSoftSpeech() {
        val weak = FloatArray(blank.size) { .008f }
        val input = EndpointInput(8) { fail("No system query for weak audio"); false }
        repeat(10) {
            input.detectorFrame(weak, true)
            assertSame(blank, drop(input))
        }
    }

    @Test fun playbackKeepsOriginalAudioAndIsCheckedOnlyAtTheStartOfEachGap() {
        var playing = true
        var calls = 0
        val input = EndpointInput(8) { calls++; playing }
        input.detectorFrame(clear, true)
        repeat(drops) { assertSame(blank, drop(input)) }
        playing = false
        input.detectorFrame(clear, true)
        repeat(drops - 1) { assertSame(blank, drop(input)) }
        assertNotSame(blank, drop(input))
        repeat(10) { assertNotSame(blank, input.detectorFrame(blank, true)) }
        assertEquals(2, calls)
        playing = true
        assertSame(blank, drop(input))
        assertEquals(3, calls)
    }

    @Test fun expiryAndChangesInMicrophoneModeOrReadSizeBreakTheSequence() {
        val input = EndpointInput(5) { false }
        input.detectorFrame(clear, true)
        repeat(drops - 1) { drop(input) }
        assertNotSame(blank, drop(input))
        repeat(65 - triggerFrame - 1) { assertNotSame(blank, input.detectorFrame(blank, true)) }
        assertSame(blank, input.detectorFrame(blank, true))
        input.detectorFrame(clear, true)
        assertNotSame(blank, input.detectorFrame(blank, true))
        repeat(windowFrames) { input.detectorFrame(quiet, true) }
        input.detectorFrame(clear, true)
        assertSame(blank, input.detectorFrame(blank, true))
        repeat(drops - 1) { drop(input) }
        assertSame(blank, input.detectorFrame(blank, false))
        input.detectorFrame(clear, true)
        assertSame(blank, drop(input))
        repeat(drops - 1) { drop(input) }
        val grid = FloatArray(SoftSpeech.FRAME)
        assertSame(grid, input.detectorFrame(grid, true))
        input.detectorFrame(clear, true)
        assertSame(blank, drop(input))
        repeat(drops - 1) { drop(input) }
        input.reset()
        input.detectorFrame(clear, true)
        assertSame(blank, drop(input))
        input.detectorFrame(FloatArray(17), true)
        input.detectorFrame(clear, true)
        repeat(drops) { assertSame(blank, drop(input)) }
    }

    @Test fun softEndCanFollowAStrongVowelButDoesNotArmTheNextUtterance() {
        val input = EndpointInput(5) { false }
        val fading = FloatArray(blank.size) { .008f }
        input.detectorFrame(clear, true)
        repeat(drops) { drop(input) }
        repeat(46 - triggerFrame) { input.detectorFrame(fading, true) }
        // 首音过去 940 ms，尾音仍在。到 1300 ms 不能再把后面的轻声当作本句。
        assertNotSame(blank, input.detectorFrame(blank, true))
        repeat(17) { input.detectorFrame(fading, true) }
        assertSame(blank, input.detectorFrame(blank, true))
    }

    @Test fun sameSilenceKeepsItsReferenceWhenTheFirstTransitionExpires() {
        val input = EndpointInput(8) { false }
        repeat(drops - 1) { drop(input) } // 第一次跳变出现在第 20 ms
        repeat(windowFrames - triggerFrame - 1) { input.detectorFrame(blank, true) }
        input.detectorFrame(clear, true)
        assertNotSame(blank, drop(input)) // 距第一次跳变过期还剩两帧
        assertNotSame(blank, input.detectorFrame(blank, true))
        // 第一次跳变已过期。半途撤掉静音参照会制造一次新的跳变。
        repeat(6) { assertNotSame(blank, input.detectorFrame(blank, true)) }
        input.detectorFrame(clear, true)
        assertSame(blank, input.detectorFrame(blank, true))
    }

    @Test fun aLaterDropCannotRestartCorrectionUsingAnEarlierCommand() {
        val input = EndpointInput(8) { false }
        input.detectorFrame(clear, true)
        repeat(drops) { drop(input) }
        repeat(28 - triggerFrame) { input.detectorFrame(blank, true) }
        // 最后一次明显发声已过去 600 ms。不能把新出现的一段底噪也算作这句的尾音。
        assertSame(blank, drop(input))
        input.detectorFrame(clear, true)
        assertNotSame(blank, drop(input))
    }

    @Test fun originalSamplesSurvivePartialCutsBufferReuseAndRingWrap() {
        val input = EndpointInput(8) { false }
        repeat(419) { input.detectorFrame(blank, true) }
        input.detectorFrame(clear, true)
        repeat(drops - 1) { drop(input) }
        val faint = FloatArray(blank.size) { (it % 7 - 3) / 327680f }
        val expected = faint.copyOf()
        val marked = drop(input, faint)
        val start = (419 + triggerFrame) * blank.size
        assertNotSame(faint, marked)
        assertTrue(input.adjustedSince(start - 1))
        assertFalse(input.adjustedSince(start + blank.size))
        faint.fill(.25f) // 系统复用下一帧的缓冲区。
        val following = input.detectorFrame(quiet, true)
        val clip = (quiet + marked + following).copyOfRange(129, 811)
        assertArrayEquals((quiet + expected + quiet).copyOfRange(129, 811),
            input.original(start - quiet.size + 129, clip), 0f)
        val part = marked.copyOfRange(47, 169)
        assertArrayEquals(expected.copyOfRange(47, 169), input.original(start + 47, part), 0f)
        val ordinary = FloatArray(blank.size) { 1f / 32768f }
        assertArrayEquals(ordinary, input.original(start - 400 * blank.size, ordinary.copyOf()), 0f)
        input.reset()
        assertFalse(input.adjustedSince(0))
        assertArrayEquals(ordinary, input.original(start, ordinary.copyOf()), 0f)
    }

    @Test fun longUnfinishedUtteranceCannotOverwriteOriginalEvenAfterPreview() {
        val input = EndpointInput(8) { false }
        fun trigger(): FloatArray {
            input.detectorFrame(clear, true)
            repeat(drops - 1) { drop(input) }
            return drop(input)
        }
        val first = trigger()
        val at = triggerFrame * blank.size
        assertNotSame(blank, first)
        assertArrayEquals(blank, input.original(at, first.copyOf()), 0f)
        repeat(400 - triggerFrame - 1) { input.detectorFrame(blank, true) }
        assertSame(blank, trigger())
        assertArrayEquals(blank, input.take(at, first.copyOf()), 0f)
        repeat(400 - triggerFrame - 1) { input.detectorFrame(blank, true) }
        assertNotSame(blank, trigger())
    }

    @Test fun previewSeesOnlyOriginalAudioAndAnActualChangedEndingCannotBeReused() {
        val input = EndpointInput(8) { false }
        val at = blank.size * triggerFrame
        val tail = FloatArray(blank.size) { 1e-7f }
        val frames = listOf(clear) + List(drops - 1) { listOf(quiet, blank) }.flatten() + listOf(quiet, tail)
        val detector = object : EndpointPreview.Detector {
            var pos = 0
            override fun accept(frame: FloatArray): EndpointPreview.Segment? {
                pos += frame.size
                return if (pos == at + frame.size) EndpointPreview.Segment(at, frame.copyOf()) else null
            }
            override fun reset() { pos = 0 }
            override fun close() {}
        }
        EndpointPreview(detector, { it }, { true }).use { preview ->
            for (frame in frames) {
                preview.offer(input.detectorFrame(frame, true), true, false, input) { true }
            }
            assertArrayEquals(tail, preview.finish(at, tail.copyOf()), 0f)
            input.reset()
            preview.reset()
            for (frame in frames) {
                preview.offer(input.detectorFrame(frame, true), true, false, input) { true }
            }
            assertNull(preview.finish(at, tail + .01f))
            assertEquals(1, preview.reused)
        }
    }
}

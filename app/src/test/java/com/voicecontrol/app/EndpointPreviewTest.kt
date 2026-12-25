package com.voicecontrol.app

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class EndpointPreviewTest {
    private val frame = FloatArray(320)
    private val audio = FloatArray(2180) { it / 3000f }

    private class Detector(var next: EndpointPreview.Segment? = null) : EndpointPreview.Detector {
        var resets = 0
        var closed = false
        override fun accept(frame: FloatArray) = next.also { next = null }
        override fun reset() { resets++ }
        override fun close() { closed = true }
    }

    @Test fun resultIsOnlyForTheExactStartAndAllOfTheConfirmedAudioOnce() {
        val detector = Detector()
        EndpointPreview(detector, { "点击二" }, { true }).use { p ->
            fun offer() {
                detector.next = EndpointPreview.Segment(52, audio)
                p.offer(frame, true, false) { true }
            }
            offer()
            offer()
            assertEquals(1, p.started)
            assertEquals("点击二", p.finish(52, audio.copyOf()))
            assertNull(p.finish(52, audio))
            // 用户接着补了一个「十」，或者开头、尾音、分段有所不同。
            for (other in listOf(audio + .1f, audio.copyOf(audio.size - 1),
                audio.copyOf().also { it[it.lastIndex] += .0001f })) {
                offer()
                assertNull(p.finish(52, other))
            }
            offer()
            assertNull(p.finish(53, audio))
            offer()
            assertNull(p.finish(null, null))
            assertEquals(1, p.reused)
        }
        assertTrue(detector.closed)
    }

    @Test fun modeChangeMicrophoneChangeAndPlaybackCannotReuseEarlierResults() {
        val detector = Detector()
        var allowed = true
        EndpointPreview(detector, { "返回" }, { allowed }).use { p ->
            fun offer() {
                detector.next = EndpointPreview.Segment(0, audio)
                p.offer(frame, true, false) { true }
            }
            offer()
            p.offer(frame, false, false) { true }
            assertNull(p.finish(0, audio))
            assertEquals(1, detector.resets)
            repeat(6) { p.offer(frame, true, false) { true } }
            offer()
            assertEquals("返回", p.finish(2560, audio))
            offer()
            p.reset()
            assertNull(p.finish(2560, audio))
            allowed = false
            offer()
            assertNull(p.finish(0, audio))
            assertEquals(3, p.started)
        }
    }

    @Test fun longSpeechNoPrimarySpeechAndSlowModesKeepOriginalPath() {
        for (level in 1..10) assertEquals(level < 9, EndpointPreview.enabled(level))
        assertEquals(4 * EndpointPreview.WINDOW,
            ((RecognitionSensitivity.minSilence(8) * 16000).toInt() - (EndpointPreview.GAP * 16000).toInt()))
        val detector = Detector()
        EndpointPreview(detector, { error("must not start") }, { true }).use { p ->
            detector.next = EndpointPreview.Segment(0, audio)
            p.offer(frame, true, true) { true }
            detector.next = EndpointPreview.Segment(0, audio)
            p.offer(frame, true, false) { false }
            detector.next = EndpointPreview.Segment(0, FloatArray(EndpointPreview.MAX_SAMPLES + 1))
            p.offer(frame, true, false) { true }
            p.offer(FloatArray(1600), true, false) { true }
            assertEquals(0, p.started)
        }
    }

    @Test fun failureFallsBackWithoutStartingAnotherJob() {
        val detector = Detector(EndpointPreview.Segment(0, audio))
        EndpointPreview(detector, { error("decode failed") }, { true }).use { p ->
            p.offer(frame, true, false) { true }
            assertNull(p.finish(0, audio))
            detector.next = EndpointPreview.Segment(0, audio)
            p.offer(frame, true, false) { true }
            assertEquals(1, p.started)
        }
    }

    @Test(timeout=6000) fun workerFinishesBeforeModelCanBeReusedOrReleased() {
        val decoding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val detector = Detector(EndpointPreview.Segment(0, audio))
        val p = EndpointPreview(detector, {
            decoding.countDown()
            release.await(3, TimeUnit.SECONDS)
            done.countDown()
            "返回"
        }, { true })
        try {
            p.offer(frame, true, false) { true }
            assertTrue(decoding.await(2, TimeUnit.SECONDS))
            // 正在转写时收音线程仍可采集后半句。
            p.offer(frame, true, false) { true }
            assertEquals(1L, done.count)
            release.countDown()
        } finally {
            p.close()
        }
        assertEquals(0L, done.count)
        assertEquals(0, p.reused)
        assertTrue(detector.closed)
    }
}

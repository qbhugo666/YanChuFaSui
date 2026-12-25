package com.voicecontrol.app

import org.junit.Assert.*
import org.junit.Test

class CapsuleWaveTest {
    @Test fun gainDoesNotFlattenTheMeterAndQuietVoiceIsVisible() {
        fun at(level: Float, gain: Float = 1f) = CapsuleMeter().level(level * gain, gain, 320)
        assertEquals(0f, at(.0001f), 0f)
        assertEquals(0f, at(Float.NaN), 0f)
        assertEquals(at(.001f), at(.001f, 8f), .001f)
        assertTrue(at(.001f) > .25f)
        assertTrue(at(.001f) < at(.01f))
        assertTrue(at(.01f) < at(.04f))
        assertTrue(at(.1f) < 1f)
    }

    @Test fun constantFloorSettlesButNewSpeechStillWakesTheMeter() {
        for (samples in listOf(320, 1600)) {
            val meter = CapsuleMeter()
            repeat(160000 / samples) { meter.level(.001f, 1f, samples) }
            assertEquals(0f, meter.level(.001f, 1f, samples), 0f)
            assertTrue(meter.level(.005f, 1f, samples) > .3f)
            meter.reset()
            assertTrue(meter.level(.001f, 1f, samples) > .25f)
        }
    }

    @Test fun smoothAtDifferentRefreshRatesAndStopsAfterLastSample() {
        fun cycle(frameMs: Long): FloatArray {
            val wave = CapsuleWave()
            assertTrue(wave.advance(0L, .6f, 0L))
            assertTrue(wave.bars[4] > .3f)
            for (t in frameMs..96L step frameMs) wave.advance(t, .6f, 0L)
            assertTrue(wave.bars.all { it in 0f..1f })
            val peak = wave.bars.copyOf()
            assertTrue(wave.advance(160L, .6f, 0L))
            assertTrue(wave.bars[4] < peak[4])
            assertFalse(wave.advance(1000L, .6f, 0L))
            assertTrue(wave.bars.all { it == 0f })
            return peak
        }
        assertArrayEquals(cycle(16L), cycle(8L), .001f)
    }

    @Test fun nineBarsFollowTheActualPulseWithDistinctAttackAndRelease() {
        val wave = CapsuleWave()
        assertEquals(9, wave.bars.size)
        assertTrue(wave.advance(0L, 1f, 0L))
        assertTrue(wave.bars[4] > .5f)
        assertEquals(0f, wave.bars.first(), 0f)
        assertEquals(0f, wave.bars.last(), 0f)
        wave.advance(16L, 1f, 0L)
        val before = wave.bars.copyOf()
        // 当前音量降低时，中心已回落，两侧仍应显示真实的上一个峰值。
        wave.advance(32L, .1f, 32L)
        assertTrue(wave.bars[4] < before[4])
        assertTrue(wave.bars[2] > before[2])
        wave.advance(48L, .1f, 32L)
        wave.advance(64L, .1f, 32L)
        wave.advance(80L, .1f, 32L)
        assertTrue(wave.bars.all { it > 0f && it <= 1f })
        assertNotEquals(wave.bars[1], wave.bars[7], .001f)
    }

    @Test fun hidingDropsDelayedPeaksAndSustainedSpeechStaysBounded() {
        val wave = CapsuleWave()
        for (t in 0L..400L step 20L) {
            assertTrue(wave.advance(t, 2f, t))
            assertTrue(wave.bars.all { it in 0f..1f })
        }
        wave.reset()
        assertFalse(wave.advance(420L, 0f, -1L))
        assertTrue(wave.bars.all { it == 0f })
    }

    @Test fun oldLevelIsDiscardedAndThereIsNoIdleAnimation() {
        val wave = CapsuleWave()
        assertFalse(wave.advance(1000L, .7f, 0L))
        assertTrue(wave.advance(1020L, 1f, 1020L))
        wave.reset()
        assertFalse(wave.advance(1040L, 0f, 1040L))
        assertTrue(wave.bars.all { it == 0f })
    }
}

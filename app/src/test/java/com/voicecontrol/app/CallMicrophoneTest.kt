package com.voicecontrol.app

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Test

class CallMicrophoneTest {
    @Test fun sharedCaptureSurvivesKeyboardClosingWhileAnotherRecorderIsStillActive() {
        val policy = SharedCapturePolicy()
        assertEquals(true, policy.decide(true, true, true, 2))
        assertEquals(true, policy.decide(true, false, false, 2))
        assertEquals(false, policy.decide(true, false, false, 1))
        assertEquals(true, policy.decide(true, true, true, null))
        assertEquals(false, policy.decide(true, false, false, null))
    }

    @Test fun bothPhoneAndVoiceCallsStaySharedUntilNormalModeIsStable() {
        for (mode in listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) {
            val delay = CallEndDelay()
            val daily = CallMicrophone.select(AudioManager.MODE_NORMAL, 37, true)
            val active = CallMicrophone.select(mode, 37, true)
            assertEquals(CallMicrophone.SHARED, active)
            assertEquals(0L, delay.remaining(daily, active, 0))
            assertEquals(1200L, delay.remaining(active, daily, 1000))
            assertEquals(1L, delay.remaining(active, daily, 2199))
            assertEquals(0L, delay.remaining(active, daily, 2200))
        }
    }

    @Test fun keyboardSharingStartsOnSilenceAndEndsWhenKeyboardCloses() {
        val p = SharedCapturePolicy()
        assertEquals(false, p.decide(true, true, false, null))
        assertEquals(true, p.decide(true, true, true, null))
        assertEquals(true, p.decide(true, true, false, null))
        assertEquals(false, p.decide(true, false, false, null))
    }
    @Test fun competitionOutsideKeyboardNeedsActualSilenceAndEndsWhenPeerLeaves() {
        val p = SharedCapturePolicy()
        assertEquals(false, p.decide(true, false, false, 2))
        assertEquals(true, p.decide(true, false, true, 2))
        assertEquals(true, p.decide(true, false, false, 2))
        assertEquals(false, p.decide(true, false, false, 1))
    }
    @Test fun hiddenPeerDoesNotCauseRepeatedRestartsAndLosingEligibilityResets() {
        val p = SharedCapturePolicy()
        assertEquals(true, p.decide(true, false, true, 1))
        assertEquals(true, p.decide(true, false, false, 1))
        assertEquals(false, p.decide(false, true, true, 2))
    }
    @Test fun dailyCaptureOnlyInNormalMode() {
        assertEquals(CallMicrophone.DAILY, CallMicrophone.select(AudioManager.MODE_NORMAL, 34, true))
        for (mode in listOf(AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_IN_CALL,
                AudioManager.MODE_RINGTONE, AudioManager.MODE_CALL_SCREENING, AudioManager.MODE_CALL_REDIRECT,
                AudioManager.MODE_COMMUNICATION_REDIRECT, AudioManager.MODE_INVALID)) {
            assertEquals(CallMicrophone.SHARED, CallMicrophone.select(mode, 34, true))
        }
    }

    @Test fun yieldsWhenSharingIsUnavailable() {
        assertEquals(CallMicrophone.YIELD, CallMicrophone.select(AudioManager.MODE_IN_CALL, 28, true))
        assertEquals(CallMicrophone.YIELD, CallMicrophone.select(AudioManager.MODE_IN_COMMUNICATION, 34, false))
    }

    @Test fun briefNormalModeBetweenRingingAndAnswerDoesNotRestoreDailyCapture() {
        val delay = CallEndDelay()
        val shared = CallMicrophone.SHARED
        val daily = CallMicrophone.DAILY
        assertEquals(0L, delay.remaining(daily, shared, 0))
        assertEquals(1200L, delay.remaining(shared, daily, 500))
        assertEquals(0L, delay.remaining(shared, shared, 600))
        assertEquals(1200L, delay.remaining(shared, daily, 5000))
        assertEquals(1L, delay.remaining(shared, daily, 6199))
        assertEquals(0L, delay.remaining(shared, daily, 6200))
    }
}

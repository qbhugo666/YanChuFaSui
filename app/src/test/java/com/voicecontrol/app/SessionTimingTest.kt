package com.voicecontrol.app

import com.voicecontrol.app.SessionTiming.Continuation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTimingTest {
    private val start = 123_456L
    private fun at(minute: Int) = start + minute * SessionTiming.MINUTE_MS

    @Test fun explicitResetCreatesANewClockOnlyDuringTheFinalReminder() {
        val t = SessionTiming(start, listOf(5, 20))
        val end = at(25)
        fun reset(phrase: String = "重置", atMs: Long = end - 1000, heard: Long? = atMs,
                  debug: Boolean = true, mode: String = "ordinary", current: String = mode) =
            t.nextRound(phrase, heard, atMs, debug, mode, current)
        assertEquals(null, reset(atMs = at(5) - 10))
        assertEquals(Continuation.ADVANCED, t.continueAt(at(5) - 1))
        assertEquals(Continuation.ADVANCED, t.continueAt(at(20) - 1))
        for (word in listOf("充值","重制","请重置","重置密码","不要重置","重置？","继续"))
            assertEquals(null, reset(word))
        for (mode in listOf("dictation", "capture", "long_press_standby")) {
            assertEquals(null, reset(mode = mode, current = "ordinary"))
            assertEquals(null, reset(current = mode))
        }
        assertEquals(null, reset(atMs = end - 20_001))
        assertEquals(null, reset(atMs = end, heard = end - 5))
        assertEquals(null, reset(heard = end - 20_001))
        assertEquals(null, reset(heard = null))
        assertEquals(null, reset(debug = false))
        assertFalse(t.reminder(false).contains("重置"))
        assertTrue(t.reminder(true).contains("重置"))
        val next = reset("重置。", end - 20_000)!!
        assertEquals(end, t.hardDeadlineMs)
        assertTrue(t.expired(end))
        assertFalse(next.expired(end))
        assertEquals(2, next.confirmationsRemaining)
        assertEquals(end - 20_000 + 5 * SessionTiming.MINUTE_MS, next.deadlineMs)
        assertEquals(end - 20_000 + 25 * SessionTiming.MINUTE_MS, next.hardDeadlineMs)
        assertEquals(null, next.nextRound("重置", end - 1100, end - 1000, true, "ordinary", "ordinary"))
    }

    @Test fun continuousRoundsStillStopUnlessTheUserAsksAgain() {
        val original = SessionTiming(start, emptyList())
        val at = original.hardDeadlineMs - 1
        val second = original.nextRound("重置", at, at, true, "ordinary", "ordinary")!!
        assertEquals(0, second.confirmationsRemaining)
        assertEquals(at + 25 * SessionTiming.MINUTE_MS, second.deadlineMs)
        assertTrue(second.expired(second.hardDeadlineMs))
    }

    @Test fun existingAndInvalidSettingsUseTheFourDefaultConfirmations() {
        for (bad in listOf(null, "0", "25", "26", "10,5", "5,5", "1,,24", "99999999999", "5,10,")) {
            assertEquals(SessionTiming.DEFAULT_CONFIRMATIONS, SessionTiming.decode(bad))
        }
        assertEquals(emptyList<Int>(), SessionTiming.decode(""))
        assertEquals(listOf(2, 15, 24), SessionTiming.decode("2,15,24"))
        assertEquals(listOf(2, 13, 9, 1), SessionTiming.segmentMinutes(listOf(2, 15, 24)))
    }

    @Test fun continuousSessionRunsWithoutConfirmationAndStopsAt25Minutes() {
        val timing = SessionTiming(start, emptyList())
        assertEquals(at(25), timing.deadlineMs)
        assertEquals(at(25) - 20_000L, timing.reminderMs)
        assertFalse(timing.expired(at(5)))
        assertEquals(Continuation.FINAL, timing.continueAt(at(20)))
        assertEquals(Continuation.FINAL, timing.continueAt(at(25) - 1))
        assertEquals(0, timing.confirmedCount)
        assertTrue(timing.expired(at(25)))
        assertEquals(Continuation.EXPIRED, timing.continueAt(at(25)))
    }

    @Test fun allowsConfirmationOnlyInTheLast20SecondsAndDoesNotShiftTheTimeline() {
        val timing = SessionTiming(start, listOf(15))
        assertEquals(at(15), timing.deadlineMs)
        assertEquals(Continuation.EARLY, timing.continueAt(at(15) - 20_001))
        assertTrue(timing.inReminderWindow(at(15) - 20_000))
        assertEquals(Continuation.ADVANCED, timing.continueAt(at(15) - 20_000))
        assertEquals(at(25), timing.deadlineMs)
        assertEquals(Continuation.FINAL, timing.continueAt(at(15) - 19_999))
        assertEquals(1, timing.confirmedCount)
    }

    @Test fun aMissedCheckpointCannotBeRevivedByALateConfirmation() {
        val timing = SessionTiming(start, listOf(5, 10, 15))
        assertTrue(timing.expired(at(5)))
        assertFalse(timing.inReminderWindow(at(5)))
        assertEquals(Continuation.EXPIRED, timing.continueAt(at(5)))
        assertEquals(Continuation.EXPIRED, timing.continueAt(at(5) + 1))
        assertEquals(0, timing.confirmedCount)
    }

    @Test fun allPossibleMinuteBoundariesStillEndAtTheSameHardDeadline() {
        val points = (1..24).toMutableList()
        val timing = SessionTiming(start, points)
        points.clear() // 保存新设置只能影响之后开始的会话。
        for (minute in 1..24) {
            assertEquals(at(minute), timing.deadlineMs)
            assertEquals(at(25), timing.hardDeadlineMs)
            assertEquals(Continuation.ADVANCED, timing.continueAt(at(minute) - 1))
        }
        assertEquals(at(25), timing.deadlineMs)
        assertEquals(Continuation.FINAL, timing.continueAt(at(25) - 1))
        assertEquals(Continuation.EXPIRED, timing.continueAt(at(25) + 1_000))
    }
}

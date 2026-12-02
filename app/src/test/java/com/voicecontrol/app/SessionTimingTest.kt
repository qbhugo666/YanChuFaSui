package com.voicecontrol.app

import com.voicecontrol.app.SessionTiming.Continuation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTimingTest {
    private val start = 123_456L
    private fun at(minute: Int) = start + minute * SessionTiming.MINUTE_MS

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

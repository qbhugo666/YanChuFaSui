package com.voicecontrol.app

import com.voicecontrol.app.LabSpeechEdge.Event
import org.junit.Assert.assertEquals
import org.junit.Test

class LabSpeechEdgeTest {
    private val edge = LabSpeechEdge()
    private val owner = Any()
    private fun frame(voice: Boolean, task: Any? = owner, samples: Int = 320) =
        edge.frame(task, voice, samples)

    @Test fun theVoiceThatStartsNavigationCannotInterruptIt() {
        frame(false, null)
        assertEquals(Event.NONE, frame(true, null))
        // 云端还在等上句结果，这句话已开口，随后才启动上句要求的导航。
        repeat(60) { assertEquals(Event.NONE, frame(true)) }
        assertEquals(Event.NONE, frame(false))
        assertEquals(Event.START, frame(true))
    }

    @Test fun oneOnsetPerUtteranceWithHeartbeatOnlyDuringSpeech() {
        repeat(20) { assertEquals(Event.NONE, frame(false)) }
        repeat(3) {
            assertEquals(Event.START, frame(true))
            repeat(2) {
                repeat(4) { assertEquals(Event.NONE, frame(true)) }
                assertEquals(Event.ONGOING, frame(true))
            }
            repeat(10) { assertEquals(Event.NONE, frame(false)) }
        }
    }

    @Test fun losingTheTaskCannotTransferPausedSpeechToANewTask() {
        frame(false)
        assertEquals(Event.START, frame(true))
        assertEquals(Event.NONE, frame(true, null))
        repeat(10) { assertEquals(Event.NONE, frame(true)) }
        frame(false)
        assertEquals(Event.START, frame(true))
        val other = Any()
        repeat(10) { assertEquals(Event.NONE, frame(true, other)) }
        frame(false, other)
        assertEquals(Event.START, frame(true, other))
    }

    @Test fun aShortNoiseBurstNeverRenewsDuringSilence() {
        frame(false)
        assertEquals(Event.START, frame(true))
        repeat(150) { assertEquals(Event.NONE, frame(false)) }
        assertEquals(Event.START, frame(true))
    }

    @Test fun switchingRecordersOrEnteringMidWordRequiresAFreshOnset() {
        repeat(2) {
            repeat(6) { assertEquals(Event.NONE, frame(true, samples = 1600)) }
            frame(false)
            assertEquals(Event.START, frame(true))
            assertEquals(Event.ONGOING, frame(true, samples = 1600))
            edge.reset()
        }
    }
}

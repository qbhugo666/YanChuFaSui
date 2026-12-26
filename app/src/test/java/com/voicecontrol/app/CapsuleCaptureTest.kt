package com.voicecontrol.app

import org.junit.Assert.*
import org.junit.Test

class CapsuleCaptureTest {
    private class Display {
        var visible = true
        var draw: Runnable? = null
        val scheduled = mutableMapOf<Runnable, Long>()
        var sent = 0
        var rejected = 0
        val gate = CapsuleCapture({ visible = it }, { callback ->
            draw = callback
            val detach: () -> Unit = { draw = null }
            detach
        }, { r, time -> scheduled[r] = time }, { scheduled.remove(it) })

        fun snap(success: Boolean = true) = gate.request({
            check(!visible) { "胶囊仍在画面中" }
            sent++
            success
        }, { rejected++ })
        fun next() = scheduled.keys.single().also { scheduled.remove(it) }.run()
    }

    @Test fun transparentFrameWinsWithoutWaitingForTheTimeout() = with(Display()) {
        assertTrue(snap())
        assertFalse(visible)
        assertEquals(0, sent)
        val late = scheduled.keys.single()
        draw!!.run()
        assertNull(draw)
        assertEquals(1, sent)
        late.run()
        assertEquals(1, sent)
        assertFalse(visible)
        assertTrue(scheduled.values.single() in 200L..500L)
        next()
        assertTrue(visible)
        assertEquals(0, rejected)
    }

    @Test fun missedFrameCannotLoseTheMomentOrTakeTwice() = with(Display()) {
        assertTrue(snap())
        val stale = draw!!
        assertTrue(scheduled.values.single() in 1L..80L)
        next()
        assertNull(draw)
        stale.run()
        assertEquals(1, sent)
        next()
        assertTrue(visible)
    }

    @Test fun aSecondAcceptedShotExtendsOnlyTheHiddenInterval() = with(Display()) {
        assertTrue(snap())
        assertFalse(snap())
        draw!!.run()
        val oldReveal = scheduled.keys.single()
        assertTrue(snap())
        assertEquals(2, sent)
        oldReveal.run()
        assertFalse(visible)
        next()
        assertTrue(visible)
    }

    @Test fun rejectionRestoresTheCapsuleWithoutRetrying() = with(Display()) {
        assertTrue(snap(success = false))
        val old = draw!!
        old.run()
        old.run()
        assertTrue(visible)
        assertTrue(scheduled.isEmpty())
        assertEquals(1, rejected)
        assertEquals(1, sent)
    }

    @Test fun stoppingBeforeTheFrameCannotShootInTheNextSession() = with(Display()) {
        snap()
        val old = draw!!
        gate.stop()
        assertNull(draw)
        assertTrue(scheduled.isEmpty())
        assertEquals(1, rejected)
        visible = true
        snap()
        old.run()
        assertEquals(0, sent)
        draw!!.run()
        val stale = scheduled.keys.single()
        gate.stop()
        stale.run()
        assertFalse(visible)
        assertTrue(scheduled.isEmpty())
        assertEquals(1, sent)
    }
}

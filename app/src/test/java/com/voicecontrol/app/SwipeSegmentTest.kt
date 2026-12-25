package com.voicecontrol.app

import com.voicecontrol.app.NumberBadgeLayout.Bounds
import org.junit.Assert.*
import org.junit.Test

class SwipeSegmentTest {
    private val screen = Bounds(0f, 0f, 1268f, 2756f)
    private fun path(area: Bounds, dy: Float) = SwipeSegment.inArea(screen, area, 0f, dy, 52)

    @Test fun searchWithKeyboardAndVoiceBarHasTheSameSafeStrokeInBothDirections() {
        val keyboard = screen.copy(top = 1751f)
        val visible = screen.copy(bottom = ScrollPanel.visibleBottom(screen, listOf(keyboard)))
        val results = visible.copy(top = 1346f)
        val button = Bounds(406f, 1549f, 862f, 1751f)
        val area = requireNotNull(ScrollPanel.aboveKeyboardBar(visible, results, listOf(button)))
        assertEquals(SwipeSegment(634f, 1498.25f, 634f, 1396.75f), path(area, -1f))
        assertEquals(SwipeSegment(634f, 1396.75f, 634f, 1498.25f), path(area, 1f))
        assertTrue(path(area, -1f)!!.inside(results))
        assertFalse(path(area, -1f)!!.inside(results.copy(top = 1430f)))
        assertNull(path(results.copy(bottom = 1396f), -1f))
    }

    @Test fun liveRoomGesturesNeverTouchTheEmbeddedFeed() {
        val messages = Bounds(39f, 1950f, 1073f, 2522f)
        val area = ScrollPanel.interior(screen, listOf(screen, messages)) ?: screen
        for (direction in listOf(-1f, 1f)) {
            val line = requireNotNull(path(area, direction))
            assertEquals(634f, line.startX, 0f)
            assertEquals(1378f, (line.startY + line.endY) / 2, .01f)
            assertTrue(line.inside(screen.copy(bottom = messages.top)))
            assertFalse(line.inside(messages))
            assertEquals(507.2f, line.dist, .01f)
        }
    }
}

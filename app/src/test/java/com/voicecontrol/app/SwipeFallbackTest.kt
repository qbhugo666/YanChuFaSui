package com.voicecontrol.app

import com.voicecontrol.app.NumberBadgeLayout.Bounds
import com.voicecontrol.app.SwipeFallback.Row
import org.junit.Assert.*
import org.junit.Test

class SwipeFallbackTest {
    private val full = Bounds(0f, 0f, 1268f, 2756f)
    private val panel = full.copy(top = 893f, bottom = 2511f)
    private val row = Row(10, panel.copy(bottom = 1100f), 10, 0)
    private val second = Row(11, panel.copy(top = 1100f, bottom = 1300f), 11, 0)
    private val up = SwipeFallback.Request("test", 77, vertical = true, forward = true)
    private val before = SwipeFallback.Position(up, 77, full, full, panel, 19, panel, "list",
        10, listOf(row, second), up.listActionId)
    private var visible: SwipeFallback.Position? = before
    private var time = 0L
    private val queue = mutableMapOf<Runnable, Long>()
    private val policy = SwipeFallback({ time }, { r, d -> queue[r] = time + d }, { queue.remove(it) })
    private var gestures = 0
    private var checks = 0
    private var lists = 0
    private var acceptsScroll = true
    private var complete: ((Boolean) -> Unit)? = null

    private fun send(position: SwipeFallback.Position? = before, accepted: Boolean = true) =
        policy.dispatch(position, 380, {
            checks++
            visible?.let { SwipeFallback.Live(it) { lists++; acceptsScroll } }
        }) { done -> gestures++; complete = done; accepted }

    private fun advance(by: Long) {
        val end = time + by
        while (true) {
            val next = queue.minByOrNull { it.value } ?: break
            if (next.value > end) break
            time = next.value
            queue.remove(next.key)
            next.key.run()
        }
        time = end
    }

    private fun finish() {
        advance(380)
        complete?.invoke(true)
        advance(1000)
        assertTrue(queue.isEmpty())
    }

    @Test fun oneCommandRescuesOneStuckListAndOnlyAfterCompletion() {
        assertTrue(send())
        advance(380)
        assertEquals(1, checks)
        assertEquals(0, lists)
        complete!!(true)
        advance(179)
        assertEquals(0, lists)
        advance(1)
        assertEquals(1, gestures)
        assertEquals(2, checks)
        assertEquals(1, lists)
        complete!!(true)
        advance(10000)
        assertEquals(1, lists)
        assertTrue(queue.isEmpty())
    }

    @Test fun fullScreenVideoWithoutAnEligibleListNeverArmsChecks() {
        repeat(10) { assertTrue(send(null)); assertNull(complete); finish() }
        assertEquals(10, gestures)
        assertEquals(0, checks)
        assertEquals(0, lists)
    }

    @Test fun evenATransientMovementWithoutAnEventCancelsTheListAction() {
        send()
        visible = before.copy(rows = listOf(row.copy(box = row.box.copy(bottom = 1060f)), second))
        advance(200)
        visible = before
        finish()
        assertEquals(1, checks)
        assertEquals(0, lists)
    }

    @Test fun aLateMoveRecyclingOrRebindingRowsPreventsSecondScroll() {
        for (after in listOf(
            before.copy(rows = listOf(row, second.copy(box = second.box.copy(top = 1101f)))),
            before.copy(rows = listOf(row.copy(id = 12), second)),
            before.copy(rows = listOf(row.copy(row = 14), second.copy(row = 15))),
            before.copy(children = 9),
            before.copy(resource = "other"), before.copy(list = 81),
            before.copy(action = up.copy(forward = false).listActionId)
        )) {
            visible = before
            send()
            advance(380)
            complete!!(true)
            visible = after
            advance(1000)
        }
        assertEquals(0, lists)
    }

    @Test fun closingAPanelOrChangingWindowCannotScrollTheBackground() {
        for (after in listOf(null, before.copy(panel = null, listBox = full),
            before.copy(viewport = panel), before.copy(screen = panel),
            before.copy(request = up.copy(owner = "other")), before.copy(request = up.copy(window = 89)),
            before.copy(activeWindow = 99), before.copy(request = up.copy(vertical = false)))) {
            visible = before
            send()
            advance(210)
            visible = after
            finish()
        }
        assertEquals(0, lists)
    }

    @Test fun scrollingNotificationClickOrSessionEndCancelsEvenADequeuedTask() {
        send()
        advance(380)
        complete!!(true)
        val stale = queue.keys.toList()
        policy.reset()
        stale.forEach { it.run() }
        assertEquals(1, checks)
        assertEquals(0, lists)
        assertTrue(queue.isEmpty())
    }

    @Test fun aNewCommandInvalidatesBothOldGestureCallbackAndOldTimer() {
        send()
        val callback = complete!!
        val stale = queue.keys.toList()
        advance(205)
        send()
        callback(true)
        stale.forEach { it.run() }
        finish()
        assertEquals(2, gestures)
        assertEquals(1, lists)
        send()
        advance(380)
        complete!!(true)
        send(null)
        advance(1000)
        assertEquals(1, lists)
    }

    @Test fun refusedCancelledOrMissingGestureCallbacksCannotTriggerScrolling() {
        assertFalse(send(accepted = false))
        assertTrue(queue.isEmpty())
        send()
        advance(200)
        complete!!(false)
        send()
        advance(1000)
        complete!!(true)
        advance(1000)
        assertTrue(queue.isEmpty())
        assertEquals(0, lists)
    }

    @Test fun delayedMainThreadAndLateGestureCannotTriggerAnOldAction() {
        send()
        time += 410
        queue.minBy { it.value }.key.run()
        complete!!(true)
        assertTrue(queue.isEmpty())
        send()
        advance(380)
        complete!!(true)
        time += 1000
        queue.minBy { it.value }.key.run()
        assertTrue(queue.isEmpty())
        assertEquals(0, lists)
    }

    @Test fun rejectedListActionDoesNotGenerateAnExtraGesture() {
        acceptsScroll = false
        send()
        finish()
        assertEquals(1, lists)
        assertEquals(1, gestures)
    }

    @Test fun scrollDirectionMatchesTheContentTheFingerWouldReveal() {
        assertEquals(android.R.id.accessibilityActionScrollDown, up.listActionId)
        assertEquals(android.R.id.accessibilityActionScrollUp, up.copy(forward = false).listActionId)
        assertEquals(android.R.id.accessibilityActionScrollRight, up.copy(vertical = false).listActionId)
        assertEquals(android.R.id.accessibilityActionScrollLeft, up.copy(vertical = false, forward = false).listActionId)
    }

    @Test fun twoRowsMustBeSeparateInTheRequestedDirection() {
        assertFalse(SwipeFallback.separateRows(full, full, true))
        assertFalse(SwipeFallback.separateRows(full, second.box, true))
        assertFalse(SwipeFallback.separateRows(row.box, row.box.copy(top = 400f, bottom = 400f), true))
        assertTrue(SwipeFallback.separateRows(row.box, second.box, true))
        assertFalse(SwipeFallback.separateRows(row.box, second.box, false))
        assertTrue(SwipeFallback.separateRows(row.box, row.box.copy(left = 1268f, right = 2000f), false))
    }

    @Test fun onlyTheFrontListIsEligibleEvenWhenItCannotScroll() {
        assertEquals(1, ScrollPanel.listIndex(full, panel, listOf(full, panel)))
        assertEquals(0, ScrollPanel.listIndex(full, panel, listOf(panel, full)))
        assertNull(ScrollPanel.listIndex(full, panel, listOf(full)))
        assertNull(ScrollPanel.listIndex(full, panel, listOf(panel, panel)))
        assertNull(ScrollPanel.listIndex(full, null, listOf(full.copy(top = 450f), full.copy(bottom = 2500f))))
    }

    private val page = ScrollPanel.Window(77, 10, true, full)
    private val pet = ScrollPanel.Window(88, 13, false, Bounds(1030f, 1490f, 1268f, 1850f))

    @Test fun aTallEdgeStripCannotTakeTheSearchPageSwipe() {
        for (width in listOf(1f, 16f, 100f)) {
            for (strip in listOf(full.copy(right = width), full.copy(left = full.right - width))) {
                val edge = pet.copy(bounds = strip, focused = true)
                for (active in listOf(page.id, edge.id)) {
                    val window = ScrollPanel.swipeWindow(active, listOf(edge, page), true)
                    assertEquals(page, window)
                    assertEquals(634f, ScrollPanel.verticalAxis(634f, window!!.bounds.left, window.bounds.right), 0f)
                }
            }
        }
    }

    @Test fun searchUsesTheResultsOnTheVisibleSideOfTheKeyboard() {
        val outer = Bounds(0f, 312f, 1268f, 2691f)
        val inner = Bounds(0f, 1346f, 1268f, 2691f)
        for (bottom in listOf(2691f, 1751f)) {
            val strip = pet.copy(bounds = Bounds(0f, 156f, 2f, bottom))
            val keyboard = if (bottom < outer.bottom) listOf(full.copy(top = bottom)) else emptyList()
            assertEquals(page, ScrollPanel.swipeWindow(page.id, listOf(page, strip), true, full))
            assertNull(ScrollPanel.swipeWindow(strip.id, listOf(strip), true, full))
            val viewport = full.copy(bottom = ScrollPanel.visibleBottom(full, keyboard))
            assertEquals(if (keyboard.isEmpty()) full.bottom else bottom, viewport.bottom, 0f)
            val results = listOf(outer.copy(bottom = bottom), inner.copy(bottom = bottom))
            val area = ScrollPanel.interior(viewport, results) ?: viewport
            assertEquals(results.last(), area)
            assertEquals(1, ScrollPanel.listIndex(viewport, area, results))
            assertTrue(area.bottom <= bottom)
            assertEquals(634f, ScrollPanel.verticalAxis(634f, area.left, area.right), 0f)
        }
        val offToTheSide = Bounds(800f, 1500f, 1268f, 2756f)
        assertEquals(full.bottom, ScrollPanel.visibleBottom(full, listOf(offToTheSide)), 0f)
    }

    @Test fun searchGestureStartsAboveTheFloatingVoiceButtonOnTheKeyboardEdge() {
        val visible = full.copy(bottom = 1751f)
        val results = visible.copy(top = 1346f)
        val button = Bounds(406f, 1549f, 862f, 1751f)
        val before = results.bottom - (results.bottom - results.top) / 4
        assertTrue(before in button.top..button.bottom)
        val area = requireNotNull(ScrollPanel.aboveKeyboardBar(visible, results, listOf(button)))
        assertEquals(results.copy(bottom = 1549f), area)
        assertEquals(1498.25f, area.bottom - (area.bottom - area.top) / 4, .01f)
        assertEquals(1396.75f, area.top + (area.bottom - area.top) / 4, .01f)
        for (other in listOf(button.copy(right = 610f), button.copy(bottom = 1750f),
            button.copy(left = 0f, right = 1268f), visible)) {
            assertEquals(results, ScrollPanel.aboveKeyboardBar(visible, results, listOf(other)))
        }
    }

    @Test fun keyboardClippingCannotHandACommentSwipeToTheVideoBehindIt() {
        val visible = full.copy(bottom = 1751f)
        val video = visible.copy(top = 120f)
        val listAbove = visible.copy(top = 312f, bottom = 1500f)
        for (top in listOf(1540f, 1749f)) {
            val comments = visible.copy(top = top)
            for (regions in listOf(listOf(video, comments), listOf(comments, listAbove, video))) {
                val front = ScrollPanel.interior(visible, regions, keyboardCutsPage = true)
                assertEquals(comments, front)
                assertNull(ScrollPanel.listIndex(visible, front, listOf(video, listAbove)))
            }
            // 同一小块在普通页面或横滑时不能因此被提升为面板。
            assertNull(ScrollPanel.interior(visible, listOf(video, comments)))
            assertNull(ScrollPanel.interior(visible, listOf(video, comments), vertical = false, keyboardCutsPage = true))
        }
    }

    @Test fun coveredIndependentWindowOrTinyVisibleStripNeverFallsBackToThePage() {
        val keyboard = full.copy(top = 1751f)
        val comments = ScrollPanel.Window(83, 11, false, full.copy(top = 1900f, bottom = 2691f))
        assertEquals(comments, ScrollPanel.swipeWindow(page.id, listOf(page, comments), true, full))
        assertEquals(comments.bounds.top, ScrollPanel.visibleBottom(comments.bounds, listOf(keyboard)), 0f)
        val visible = full.copy(bottom = keyboard.top)
        val bar = Bounds(406f, 1549f, 862f, 1751f)
        for (top in listOf(1540f, 1600f)) {
            val front = visible.copy(top = top)
            assertEquals(front.copy(bottom = maxOf(bar.top, top)),
                ScrollPanel.aboveKeyboardBar(visible, front, listOf(bar)))
        }
    }

    @Test fun tallOrKeyboardClippedSideFeedStaysSecondaryUnlessDeclaredAsAPane() {
        val visible = full.copy(bottom = 1751f)
        for (top in listOf(755f, 1540f)) {
            val messages = Bounds(39f, top, 1073f, 1751f)
            assertTrue(ScrollPanel.bottomList(visible, messages, vertical = true))
            assertEquals(top > 1751f / 2, ScrollPanel.bottomList(visible, messages, vertical = false))
            val regions = listOf(visible, messages)
            val area = requireNotNull(ScrollPanel.interior(visible, regions, keyboardCutsPage = true))
            assertTrue(area.bottom <= messages.top)
            assertNull(ScrollPanel.listIndex(visible, area, regions))
            assertEquals(messages, ScrollPanel.interior(visible, regions,
                panes = setOf(messages), keyboardCutsPage = true))
        }
    }

    @Test fun bothDirectionsStayAboveTheLiveOverlayAndCannotReplayOnItsList() {
        for (stream in listOf(Bounds(0f, 1590f, 998f, 2480f), Bounds(270f, 1290f, 1268f, 2590f))) {
            val area = ScrollPanel.interior(full, listOf(full, stream)) ?: full
            assertTrue(area.bottom <= stream.top)
            assertEquals(634f, ScrollPanel.verticalAxis(634f, area.left, area.right), 0f)
            assertNull(ScrollPanel.listIndex(full, area, listOf(full, stream)))
        }
    }

    @Test fun measuredLiveRoomUsesTheScreenCenterWhenThereIsEnoughSpace() {
        val video = full.copy(bottom = 2691f)
        for (top in listOf(1918f, 1950f)) {
            val overlay = Bounds(0f, 1937f, 1073f, 2522f)
            val messages = Bounds(39f, top, 1073f, 2522f)
            for (regions in listOf(listOf(video, messages), listOf(messages, overlay, video))) {
                val area = requireNotNull(ScrollPanel.interior(full, regions))
                assertEquals(634f, ScrollPanel.verticalAxis(634f, area.left, area.right), 0f)
                assertEquals(1378f, (area.top + area.bottom) / 2, 0f)
                assertTrue(area.bottom <= top)
                assertNull(ScrollPanel.listIndex(full, area, listOf(video, messages)))
            }
        }
    }

    @Test fun theForegroundPanelWinsOverAnAttachedFeedAndHorizontalSwipesAreUnchanged() {
        val stream = Bounds(0f, 1590f, 998f, 2480f)
        val regions = listOf(full, stream)
        assertEquals(stream, ScrollPanel.interior(full, regions, vertical = false))
        assertEquals(stream, ScrollPanel.interior(full, regions, panes = setOf(stream)))
        for (front in listOf(panel, full.copy(top = 2000f))) {
            assertEquals(front, ScrollPanel.interior(full, regions + front))
            assertNull(ScrollPanel.listIndex(full, front, listOf(full)))
        }
    }

    @Test fun chatKeepsVerticalSwipesWhenAnEdgeWidgetFloatsAboveIt() {
        for (widget in listOf(pet, pet.copy(bounds = Bounds(0f, 910f, 300f, 1210f)))) {
            for (active in listOf(page.id, widget.id)) {
                assertEquals(page, ScrollPanel.swipeWindow(active, listOf(widget, page), true))
                assertEquals(page, ScrollPanel.swipeWindow(active, listOf(page, widget), true))
            }
            assertNull(ScrollPanel.uncoveredLane(full, page, listOf(widget, page)))
            assertEquals(widget, ScrollPanel.swipeWindow(page.id, listOf(page, widget), false))
        }
    }

    @Test fun edgeWidgetNeverRedirectsCommentsToTheVideoBehind() {
        val comments = ScrollPanel.Window(83, 11, false, panel)
        val stack = listOf(pet, comments, page)
        for (id in listOf(pet.id, page.id, comments.id)) {
            assertEquals(comments, ScrollPanel.swipeWindow(id, stack, true))
        }
        val shallow = comments.copy(bounds = full.copy(top = 2110f))
        assertEquals(shallow, ScrollPanel.swipeWindow(page.id, listOf(pet, page, shallow), true))
    }

    @Test fun focusDoesNotLetTheSidePetStealTheChatOrComments() {
        val widget = pet.copy(focused=true,bounds=Bounds(670f,490f,1268f,1880f))
        val chat = page.copy(focused=false)
        val inset = chat.copy(bounds = chat.bounds.copy(right=1215f))
        assertEquals(inset,ScrollPanel.swipeWindow(widget.id,listOf(inset,widget),true))
        val comments = ScrollPanel.Window(83,11,false,panel)
        assertEquals(chat,ScrollPanel.swipeWindow(widget.id,listOf(chat,widget),true))
        assertEquals(comments,ScrollPanel.swipeWindow(widget.id,listOf(widget,chat,comments),true))
        assertEquals(634f,ScrollPanel.verticalAxis(634f,220f,1268f),0f)
        assertEquals(1050f,ScrollPanel.verticalAxis(634f,900f,1200f),0f)
    }

    @Test fun centralDialogAndTallDrawerRemainForeground() {
        for (popup in listOf(pet.copy(bounds = Bounds(451f, 1200f, 829f, 1500f)),
            pet.copy(bounds = Bounds(950f, 180f, 1268f, 2690f)))) {
            assertEquals(popup, ScrollPanel.swipeWindow(page.id, listOf(popup, page), true))
        }
        assertNull(ScrollPanel.swipeWindow(90, listOf(pet, page), true))
    }

    @Test fun aShiftedPanelKeepsTheWholeSwipeLaneFree() {
        val shifted = panel.copy(left = 500f)
        val wideWidget = pet.copy(bounds = pet.bounds.copy(left = 810f))
        val lane = requireNotNull(ScrollPanel.uncoveredLane(shifted, page, listOf(wideWidget, page)))
        assertEquals(shifted.copy(right = 810f), lane)
        assertNull(ScrollPanel.uncoveredLane(shifted.copy(top = 2000f), page, listOf(wideWidget, page)))
    }

    @Test fun pinnedHeaderAndHorizontalTabsDoNotBecomeTheMainList() {
        val header = full.copy(top = 449f, bottom = 742f)
        val messages = full.copy(top = 742f, bottom = 2545f)
        assertEquals(1, ScrollPanel.listIndex(full, messages, listOf(header, messages)))
        assertNull(ScrollPanel.listIndex(full, null, listOf(header)))
        assertEquals(0, ScrollPanel.listIndex(full, null, listOf(full)))
    }

    @Test fun bottomSheetCanExtendPastTheVideoAndStillBlocksIt() {
        val video = full.copy(bottom = 2600f)
        val sheet = full.copy(top = 1840f)
        assertEquals(sheet, ScrollPanel.interior(full, listOf(video, sheet)))
        assertEquals(1, ScrollPanel.listIndex(full, sheet, listOf(video, sheet)))
        assertNull(ScrollPanel.listIndex(full, sheet, listOf(video)))
    }

    @Test fun singleColumnLegacyListsCanAdvanceButNeverBypassAnExplicitBoundary() {
        val down = up.copy(forward = false)
        val both = listOf(up.genericActionId, down.genericActionId)
        val rows = listOf(row, second)
        assertEquals(up.genericActionId, up.action(both, rows, null))
        assertEquals(down.genericActionId, down.action(both, rows, 1))
        assertEquals(up.listActionId, up.action(both + up.listActionId, rows, 2))
        assertNull(up.action(both + down.listActionId, rows, 1))
        assertNull(up.action(both, rows, 2))
        assertNull(up.action(both, listOf(row), 1))
        assertNull(up.action(both, rows + second.copy(box = second.box.copy(left = 1400f, right = 1600f)), null))
        assertNull(up.copy(vertical = false).action(both, rows, 1))
    }
}

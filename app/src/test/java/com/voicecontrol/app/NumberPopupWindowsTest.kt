package com.voicecontrol.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NumberPopupWindowsTest {
    private val timeline = window(3522, null, 0, 0, 0, 1268, 2756)
    private val menu = window(3542, timeline.id, 1, 500, 1895, 1110, 2022)

    @Test
    fun includesMomentsMenuAttachedAboveActivePage() {
        val unrelated = window(3600, null, 2, 0, 1600, 1200, 2400)
        val popups = NumberPopupWindows.above(timeline.id, listOf(unrelated, menu, timeline))

        assertEquals(listOf(menu), popups)
        assertTrue(NumberPopupWindows.acceptsPoint(popups, menu, 650f, 1958f))
        assertTrue(NumberPopupWindows.acceptsPoint(popups, menu, 960f, 1958f))
    }

    @Test
    fun preservesBackgroundTargetsOutsideMenuAndRejectsThoseUnderIt() {
        val popups = listOf(menu)

        assertTrue(NumberPopupWindows.acceptsPoint(popups, null, 1170f, 1958f))
        assertTrue(NumberPopupWindows.acceptsPoint(popups, null, 650f, 1800f))
        assertFalse(NumberPopupWindows.acceptsPoint(popups, null, 650f, 1958f))
        assertFalse(NumberPopupWindows.acceptsPoint(popups, menu, 1170f, 1958f))
    }

    @Test
    fun rejectsNumberFromClosedReplacedOrMovedPopup() {
        val replacement = menu.copy(id = 3543)
        val moved = menu.copy(bounds = menu.bounds.copy(left = 515f, right = 1125f))

        assertFalse(NumberPopupWindows.acceptsPoint(emptyList(), menu, 650f, 1958f))
        assertFalse(NumberPopupWindows.acceptsPoint(listOf(replacement), menu, 650f, 1958f))
        assertFalse(NumberPopupWindows.acceptsPoint(listOf(moved), menu, 650f, 1958f))
        assertTrue(NumberPopupWindows.acceptsPoint(emptyList(), null, 650f, 1958f))
    }

    @Test
    fun respectsLayerOrderForNestedMenus() {
        val submenu = window(3550, menu.id, 3, 600, 1910, 910, 2010)
        val popups = NumberPopupWindows.above(timeline.id, listOf(timeline, submenu, menu))

        assertEquals(listOf(submenu, menu), popups)
        assertFalse(NumberPopupWindows.acceptsPoint(popups, menu, 650f, 1958f))
        assertTrue(NumberPopupWindows.acceptsPoint(popups, submenu, 650f, 1958f))
        assertTrue(NumberPopupWindows.acceptsPoint(popups, menu, 960f, 1958f))
    }

    @Test
    fun leavesOrdinaryPagesAndUnrelatedWindowsOutOfPopupHandling() {
        val below = window(3475, timeline.id, -1, 0, 1800, 1000, 2100)
        val empty = window(3552, timeline.id, 3, 600, 1910, 600, 2010)
        val detached = menu.copy(parentId = 9999)
        val popups = NumberPopupWindows.above(timeline.id, listOf(timeline, below, empty, detached))

        assertTrue(popups.isEmpty())
        assertTrue(NumberPopupWindows.acceptsPoint(popups, null, 650f, 1958f))
    }

    @Test
    fun usesTheNamedButtonsVisibleCenterEvenWhenTouchBoundsExtendOutsideTheMenu() {
        val popup = window(3691, timeline.id, 1, 500, 1439, 1110, 1566)
        val label = NumberBadgeLayout.Bounds(948f, 1470f, 1044f, 1535f)
        val button = NumberBadgeLayout.Bounds(806f, 1433f, 1110f, 1572f)

        assertEquals(958f to 1502.5f, NumberPopupWindows.textButtonPoint(listOf(popup), popup, label, button))
        assertNull(NumberPopupWindows.textButtonPoint(listOf(popup), popup, label, button.copy(left = 500f, right = 804f)))
        assertNull(NumberPopupWindows.textButtonPoint(emptyList(), popup, label, button))
    }

    @Test
    fun refusesANamedButtonCoveredByAnotherPopup() {
        val label = NumberBadgeLayout.Bounds(950f, 1910f, 1050f, 2000f)
        val button = menu.bounds.copy(left = 806f)
        val top = window(3550, menu.id, 2, 900, 1895, 1110, 2022)

        assertNull(NumberPopupWindows.textButtonPoint(listOf(top, menu), menu, label, button))
    }

    private fun window(
        id: Int, parentId: Int?, layer: Int, left: Int, top: Int, right: Int, bottom: Int,
    ) = NumberPopupWindows.Window(
        id, parentId, layer,
        NumberBadgeLayout.Bounds(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()),
    )
}

package com.voicecontrol.app

import android.R.id.accessibilityActionScrollDown
import android.R.id.accessibilityActionScrollLeft
import android.R.id.accessibilityActionScrollUp
import android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
import com.voicecontrol.app.LabListSearch.Decision
import com.voicecontrol.app.LabListSearch.ListId
import com.voicecontrol.app.LabNavigator.Screen
import com.voicecontrol.app.LabNavigator.Target
import com.voicecontrol.app.NumberBadgeLayout.Bounds
import com.voicecontrol.app.SwipeFallback.Row
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class LabListSearchTest {
    private val id = ListId(4, 302, "private-list", "RecyclerView", 1080, 2200)
    private val owner = "com.android.settings"
    private fun rows(first: Int) = (0 until 3).map {
        val top = 150 + it * 170f
        Row(it + first, Bounds(10f, top, 970f, top + 168), first + it, 0)
    }
    private fun menu(first: Int, vararg labels: String): Screen {
        val list = LabListSearch.verticalMenu(id, owner, 540, rows(first), listOf(accessibilityActionScrollDown), 1)
        return Screen("page$first", owner, labels.mapIndexed { i, s -> Target(i + 1, s) },
            title = "显示与亮度", menu = requireNotNull(list))
    }

    @Test fun fontRowFromThePhoneSurvivesCollectionAndIsClickedBeforeScrolling() {
        val label = "字体样式和大小"
        val button = LabNavigatorRules.Button().apply { add(label, settingValue = true) }
        assertFalse(button.blocked)
        assertEquals(label, button.name)
        val page = menu(7, label)
        val goal = LabNavigatorRules.unambiguousGoal("帮我找到调字号的地方")
        val row = requireNotNull(LabListSearch.visible(page, goal))
        assertEquals(label, LabNavigator.selected(page, row.id, page.copy())?.label)
        assertNull(LabNavigator.selected(page, row.id, page.copy(fingerprint = "another")))
        assertEquals(label, LabNavigatorRules.title(label))
        assertTrue(LabPolicy.equivalent(goal, label))
        assertNull(LabListSearch.visible(menu(7,"字体样式和大小","字体大小"),goal))
        assertNull(LabListSearch.visible(menu(7,"字体样式和大小").copy(targets=emptyList(),unavailable=listOf(label)),goal))
        for (bad in listOf("字体商城","更改字体样式和大小并支付","字体样式和大小推荐","字体颜色"))
            assertNull(bad, LabNavigatorRules.label(bad))
    }

    @Test fun openingSettingsFromDesktopTakesOnlyTheUniqueVisibleDisplayRow() {
        val page = menu(0, "搜索", "显示与亮度", "更多设置").copy(title = "设置")
        val guide = LabNavigationGuide("字号")
        val step = LabNavigationGuide.Step.Open(page.targets[1])
        assertEquals(step, guide.next(page))
        for (other in listOf(page.copy(packageName="another"),page.copy(hasDraft=true),
            page.copy(unavailable=listOf("显示和亮度")), menu(0,"显示","显示与亮度").copy(title="设置")))
            assertNotEquals(step,guide.next(other))
        guide.moved(step)
        assertNotEquals(step,guide.next(page))
        assertNotEquals(step, LabNavigationGuide("收藏").next(page))
    }

    @Test fun oneVisibleEquivalentNeedsNoModelAndExactTextWins() {
        val requested = LabNavigatorRules.unambiguousGoal("帮我找到调字号的地方")
        assertEquals("字号", requested)
        val visible = menu(4, "字体大小与粗细", "搜索")
        assertEquals(1, LabListSearch.visible(visible, requested)?.id)
        assertNull(LabPolicy.direct(visible, requested))
        assertEquals(2, LabListSearch.visible(menu(0, "字体大小", "字号"), requested)?.id)
        assertNull(LabListSearch.visible(menu(0, "字体大小", "字体设置"), requested))
        assertNull(LabListSearch.visible(menu(0, "深色模式"), "深色模式"))
        assertNull(LabListSearch.visible(menu(0, "打开开关"), "打开开关"))
        assertNull(LabListSearch.visible(visible, null))
    }

    @Test fun clippedEntryCanBeRevealedButMustNotCompeteWithAnotherMatch() {
        val clipped = menu(0, "搜索").copy(unavailable = listOf("字体大小"))
        assertFalse(LabListSearch.ambiguous(clipped, "字号"))
        assertEquals(Decision.SCROLL, LabListSearch().next(clipped, "字号"))
        val ambiguous = clipped.copy(targets = listOf(Target(1, "字体设置")))
        assertTrue(LabListSearch.ambiguous(ambiguous, "字号"))
        assertNull(LabListSearch.visible(ambiguous, "字号"))
        assertTrue(LabListSearch.ambiguous(clipped.copy(unavailable = listOf("字号","字号")), "字号"))
    }

    @Test fun onlySettingsMenusWithAnExplicitSettingsTargetAreEligible() {
        val search = LabListSearch()
        val screen = menu(0, "搜索")
        for (title in listOf(null, "消息", "视频号", "朋友圈", "收藏", "搜索", "网页", "推荐"))
            assertEquals(Decision.NONE, search.next(screen.copy(title = title), "字号"))
        for (goal in listOf(null, "收藏", "搜索", "深色模式", "私聊消息", "发送", "历史记录"))
            assertEquals(Decision.NONE, search.next(screen, goal))
        assertEquals(Decision.NONE, search.next(screen.copy(menu = null), "字号"))
        assertEquals(Decision.NONE, search.next(menu(0, "显示与亮度").copy(title = "设置"), "字号"))
        assertEquals(Decision.NONE, search.next(menu(0, "通用").copy(packageName = "example", title = "设置"), "字号"))
        assertEquals(Decision.NONE, search.next(menu(0, "辅助功能").copy(title = "设置"), "无障碍"))
        assertEquals(Decision.NONE, search.next(menu(0, "更多设置").copy(title = "设置"), "辅助功能"))
        assertEquals(0, search.pages)
        assertEquals(Decision.SCROLL, search.next(screen, "字号"))
    }

    @Test fun stopAtBottomAndNeverRetryTheSameViewport() {
        val search = LabListSearch()
        val page = menu(0)
        val footer = page.copy(menu = requireNotNull(page.menu).copy(action = null))
        assertEquals(Decision.END, search.next(footer, "字号"))
        assertEquals(Decision.SCROLL, search.next(page, "字号"))
        assertEquals(Decision.END, search.next(page.copy(fingerprint = "clock"), "字号"))
        assertEquals(1, search.pages)
        assertEquals(Decision.SCROLL, search.next(menu(4), "字号"))
        assertEquals(Decision.SCROLL, search.next(menu(8), "字号"))
        assertEquals(Decision.END, search.next(menu(12), "字号"))
        assertEquals(3, search.pages)
    }

    @Test fun stopOnWindowAppHeadingListOrSizeChangeAndRequireForwardProgress() {
        val start = menu(2)
        val after = menu(5, "字体大小")
        assertTrue(LabListSearch.advanced(start, after))
        assertFalse(LabListSearch.advanced(after, start))
        assertFalse(LabListSearch.advanced(start, start.copy(fingerprint = "new")))
        for (screen in listOf(after.copy(packageName = "video"), after.copy(title = "设置"), after.copy(menu = null)))
            assertFalse(LabListSearch.advanced(start, screen))
        for (other in listOf(id.copy(window = 7), id.copy(node = 91), id.copy(resource = "chat"), id.copy(width = 500)))
            assertFalse(LabListSearch.advanced(start, after.copy(menu = requireNotNull(after.menu).copy(id = other))))
    }

    @Test fun unindexedListsNeedRealMovementOfTheSameRows() {
        val page = menu(0)
        fun shifted(delta: Float, offset: Int = 0) = page.copy(menu = requireNotNull(page.menu).copy(
            rows = rows(0).map { it.copy(row = null, id = it.id + offset,
                box = it.box.copy(top = it.box.top + delta, bottom = it.box.bottom + delta)) }))
        assertTrue(LabListSearch.advanced(shifted(0f), shifted(-60f)))
        for (screen in listOf(shifted(-1f), shifted(10f), shifted(0f, 100)))
            assertFalse(LabListSearch.advanced(shifted(0f), screen))
    }

    @Test fun neverScrollHorizontalGridsAmbiguousRowsOrPastTheLastRow() {
        fun test(actions: List<Int>, items: List<Row> = rows(0), columns: Int? = 1) =
            LabListSearch.verticalMenu(id, owner, 540, items, actions, columns)
        val down = listOf(accessibilityActionScrollDown)
        assertEquals(accessibilityActionScrollDown, test(down)?.action)
        assertEquals(ACTION_SCROLL_FORWARD, test(listOf(ACTION_SCROLL_FORWARD), columns = null)?.action)
        assertNull(test(listOf(accessibilityActionScrollUp, ACTION_SCROLL_FORWARD))?.action)
        assertNull(test(down + accessibilityActionScrollLeft))
        assertNull(test(down, columns = 2))
        assertNull(test(down, rows(0).take(1)))
        assertNull(test(down, listOf(rows(0)[0], rows(0)[0])))
        assertNull(test(down, rows(0).map { it.copy(box = it.box.copy(right = 320f)) }))
    }

    @Test fun onlyCurrentVisibleChoicesLeaveThePhone() {
        val page = menu(0, "显示").copy(unavailable = listOf("消息"))
        val request: Request = LabModel.request("test", "帮我找到调字号的地方", page, emptyList())
        val buffer = Buffer()
        requireNotNull(request.body).writeTo(buffer)
        val data = buffer.readUtf8()
        assertTrue(data.contains("显示"))
        for (field in listOf("private-list", "RecyclerView", "com.android.settings", "消息", "page0"))
            assertFalse(field, data.contains(field))
    }
}

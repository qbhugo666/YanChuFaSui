package com.voicecontrol.app

import org.junit.Assert.*
import org.junit.Test

class TextWindowSearchTest {
    @Test fun meaningfulResourceNamesAreIndependentOfPackage() {
        val next = TextWindowSearch.Name("下一个")
        for (id in listOf("com.zhihu.android:id/next_arrow_view", "other.app:id/btnNext",
                "other.app:id/next_answer_button", "other.app:id/btnNextItem"))
            assertTrue(next.matchesResource(id))
        assertTrue(TextWindowSearch.Name("上一条").matchesResource("other.app:id/btnPreviousAnswer"))
        assertFalse(next.matches("下一个回答", null))
        for (id in listOf("other:id/container_layout_view", "other:id/next_payment", "other:id/arrow", "other:id/ea7"))
            assertFalse(next.matchesResource(id))
        assertTrue(TextWindowSearch.Name("展开全文").matchesResource("other:id/expandTextButton"))
        assertTrue(TextWindowSearch.Name("展开全文").matchesResource("other:id/展开全文"))
    }

    @Test fun commentListConstrainsGestureIndependentOfTreeOrder() {
        val full = NumberBadgeLayout.Bounds(0f, 0f, 1268f, 2756f)
        val comments = full.copy(top = 893f, bottom = 2511f)
        assertEquals(comments, ScrollPanel.interior(full, listOf(full, comments)))
        assertEquals(comments, ScrollPanel.interior(full, listOf(comments, full)))
        assertNull(ScrollPanel.interior(full, listOf(full)))
        assertNull(ScrollPanel.interior(full, listOf(comments, full.copy(bottom = 800f))))
    }
    private val comment = TextWindowSearch.Name("评论")
    private fun button(id: Int?, top: Int = 0, left: Int = 0) =
        TextWindowSearch.Hit("$id/$top/$left", id, top, left)
    private fun window(hit: TextWindowSearch.Hit<String>) = TextWindowSearch.Matches(hit, sawName = true)

    @Test fun requiresCompleteNameAndPreservesOtherWordsAndDigits() {
        for (label in listOf("评论", "💬 评论 ›", "评·论", "【评 论】")) assertTrue(comment.matches(label, null))
        for (label in listOf("查看评论", "评论区", "评论2", "评论A", "论评", "")) assertFalse(comment.matches(label, null))
        assertFalse(comment.matches("查看评论", "评论"))
        assertTrue(comment.matches("💬", "评论"))
        assertFalse(TextWindowSearch.Name("C").matches("C++", null))
        assertEquals("评", comment.query)
    }

    @Test fun orderingUsesDisplayedNumberBeforePositionOrDiscoveryOrder() {
        val hits = listOf(button(13), button(null), button(12, 50))
        assertEquals(12, TextWindowSearch.first(hits)?.number)
        assertEquals(12, TextWindowSearch.first(hits.reversed())?.number)
        val windows = sequenceOf(window(button(13)), window(button(12, 50)))
        assertEquals("12/50/0", TextWindowSearch.select(windows, true).target)
    }

    @Test fun withoutNumbersReadsTopToBottomThenLeftToRightWithinTheWindow() {
        val hits = listOf(button(null, 80, 5), button(null, 20, 90), button(null, 20, 30))
        assertEquals("null/20/30", TextWindowSearch.first(hits)?.target)
        val windows = sequence {
            yield(window(hits.first()))
            error("The matching foreground menu finishes the search")
        }
        assertEquals(hits.first().target, TextWindowSearch.select(windows, false).target)
    }

    @Test fun unreadableMenuDoesNotExposeButtonsBehindIt() {
        val windows = sequenceOf(TextWindowSearch.Matches<String>(complete = false), window(button(1)))
        assertEquals(TextWindowSearch.Result<String>(null, false), TextWindowSearch.select(windows, true))
        val protectedMenu = sequenceOf(window(button(13)), TextWindowSearch.Matches<String>(complete = false))
        assertEquals("13/0/0", TextWindowSearch.select(protectedMenu, true).target)
    }

    @Test fun distinguishesMissingNameFromCoveredLabel() {
        assertTrue(TextWindowSearch.select(sequenceOf(TextWindowSearch.Matches<String>()), false).missing)
        assertFalse(TextWindowSearch.select(sequenceOf(TextWindowSearch.Matches<String>(sawName = true)), false).missing)
    }

    @Test fun explicitClickKeepsNameAndNumberRoutesSeparate() {
        assertTrue(CommandRouting.isExplicitTextTap("点击评论"))
        assertEquals("评论", CommandRouting.extractTextToTap("点击评论"))
        assertFalse(CommandRouting.isExplicitTextTap("十三号"))
        assertEquals(13, CommandRouting.extractTapNumber("点击十三"))
    }
}

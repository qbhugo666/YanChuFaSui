package com.voicecontrol.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class VoiceGridTest {
    private val matcher = CommandMatcher.fromJson(listOf(File("src/main/assets/commands.json"),
        File("app/src/main/assets/commands.json")).first { it.isFile }.readText())
    private val ctx = CommandRouting.UtteranceContext(true, false, true, gridCellCount = 40)
    private fun plan(s: String) = CommandRouting.planCommand(s, ctx, matcher)
    private fun resolve(s: String, current: VoiceGrid = VoiceGrid.DEFAULT, wide: Boolean = false) =
        (plan(s) as CommandRouting.Decision.LayoutGrid).request.resolve(current, wide)

    @Test fun sameSpokenCellAlwaysZoomsUntilAnActionIsNamed() {
        // 2026-12-16 18:15，实机先写作「第二格」，随后两次写作「第二个」而点到了页面控件。
        for (s in listOf("2", "二", "第二格", "第二个", "第 2 个。", "第二", "二格", "二个",
                "2号", "格子二", "缩放到第二个", "第二个第二个", "第二格子")) {
            assertEquals(s, CommandRouting.Decision.GridZoom(2), plan(s))
        }
        assertEquals(CommandRouting.Decision.GridZoom(1), plan("一个"))
        for (s in listOf("点击第2格", "轻点第二个", "点击2", "点二", "单击第二格", "点第2号。")) {
            assertEquals(s, CommandRouting.Decision.GridTapCell(2), plan(s))
        }
        for (s in listOf("长按第2格", "按住第二个", "长按2")) {
            assertEquals(s, CommandRouting.Decision.GridLongPress(2), plan(s))
        }
        assertEquals("tap", (plan("轻点") as CommandRouting.Decision.DispatchCommand).action)
        assertEquals(CommandRouting.Decision.TapNumber(2),
            CommandRouting.planCommand("第二个", ctx.copy(gridShowing = false, labelsVisible = true), matcher))
        assertEquals(CommandRouting.DictationContentDecision.InsertText("第二个"),
            CommandRouting.planDictationContent("第二个"))
    }

    @Test fun incompleteOrNegatedGridRequestsDoNotTriggerOtherActions() {
        for (s in listOf("不要点第二格", "别点击第二个", "别清点", "我有第二个朋友", "不要长按二", "第二个字",
                "点击第八格第二个", "不要缩放到第2格")) {
            assertEquals(s, CommandRouting.Decision.IgnoreGridNumber, plan(s))
        }
        assertEquals(CommandRouting.Decision.GridZoom(12), plan("第十二哥"))
        assertEquals(CommandRouting.Decision.GridZoom(40), plan("第四十歌"))
        assertEquals(CommandRouting.Decision.GridZoom(60), plan("第六十各"))
    }

    @Test fun gridNumbersDoNotConsumeLabelsOrFoldAnOutOfRangeIndexIntoAValidOne() {
        assertEquals(CommandRouting.Decision.TapText("下一个"), plan("下一个"))
        assertEquals(CommandRouting.Decision.TapText("下一个回答"), plan("点击下一个回答"))
        assertEquals("grid_back", (plan("退回一格") as CommandRouting.Decision.DispatchCommand).action)
        assertEquals(CommandRouting.Decision.GridZoom(2), plan("网格二个"))
        for (n in listOf(110, 111, 112, 1212)) {
            assertEquals(CommandRouting.Decision.GridZoom(n), plan(n.toString()))
            assertEquals(CommandRouting.Decision.GridTapCell(n), plan("点击$n"))
            assertEquals(CommandRouting.Decision.GridLongPress(n), plan("长按$n"))
            for (shape in listOf(VoiceGrid.DEFAULT, VoiceGrid(5, 8), VoiceGrid(9, 10))) {
                val page = VoiceGrid.Page(shape)
                assertNull(page.target(n))
                assertNull(page.zoom(n))
            }
        }
        for (word in listOf("点七六号", "点七六格子")) {
            assertEquals(CommandRouting.Decision.GridTapCell(6, true), plan(word))
            assertTrue(CommandRouting.planCommand(word, ctx.copy(gridCellCount = 90), matcher)
                is CommandRouting.Decision.Ambiguous)
        }
    }

    @Test fun delayedResultCannotClickANewLayerOrThePageBehindTheGrid() {
        val parent = VoiceGrid.Page()
        val child = parent.zoom(8)!!
        fun stale(word: String, current: VoiceGrid.Page?) =
            GridNumberRouting.staleTarget(word, parent, current, matcher)
        for (word in listOf("轻点", "点击屏幕", "点击二", "长按第二格", "清点")) {
            assertFalse(stale(word, parent))
            assertTrue(word, stale(word, child))
            assertTrue(stale(word, null))
            assertTrue(stale(word, VoiceGrid.Page()))
        }
        for (word in listOf("第二格", "第二个", "二")) {
            assertFalse(stale(word, child))
            assertTrue(stale(word, null))
            assertTrue(stale(word, VoiceGrid.Page()))
        }
        for (word in listOf("退出", "退出第二格", "继续", "隐藏网格", "桌面"))
            assertFalse(stale(word, null))
    }

    @Test fun quietSecondPassMayVetoButNeverChangeAPress() {
        val grid = VoiceGrid.Page().zoom(8)!!
        for (word in listOf("第二个", "第八格", "二", "轻点", "退出", "继续", "隐藏网格")) {
            assertNull(GridNumberRouting.pressToCheck(word, grid, matcher))
        }
        assertNull(GridNumberRouting.pressToCheck("点击二", null, matcher))
        val press = requireNotNull(GridNumberRouting.pressToCheck("点击第二个", grid, matcher))
        for (heard in listOf("别点击第二个", "也点击第二个", "第二格", "点击三", "长按第二格", "不要点击第二格"))
            assertTrue(heard, GridNumberRouting.conflicts(press, heard, grid, matcher))
        for (heard in listOf("点击第二格", "点二", "轻点2", null, ""))
            assertFalse(GridNumberRouting.conflicts(press, heard, grid, matcher))
    }

    @Test fun everyGridOrdinalKeepsItsMeaningInBothScripts() {
        val digits = "零一二三四五六七八九"
        for (n in 1..VoiceGrid.MAX_CELLS) {
            val cn = if (n < 10) digits[n].toString() else
                (if (n < 20) "" else digits[n/10].toString()) + "十" + (if (n%10 == 0) "" else digits[n%10].toString())
            for (num in listOf(n.toString(), cn)) {
                for (s in listOf(num, "第$num", "第${num}个", "第${num}格", "${num}格", "${num}个")) {
                    assertEquals(s, CommandRouting.Decision.GridZoom(n), plan(s))
                }
                assertEquals(CommandRouting.Decision.GridTapCell(n), plan("点击第${num}个"))
                assertEquals(CommandRouting.Decision.GridLongPress(n), plan("长按第${num}格"))
            }
        }
    }

    @Test fun eighthThenSecondThenThirdAlwaysUseTheLatestArea() {
        fun zoom(page: VoiceGrid.Page, word: String): VoiceGrid.Page {
            val decision = CommandRouting.planCommand(word, ctx.copy(gridCellCount = page.shape.count), matcher)
            assertTrue("$word -> $decision", decision is CommandRouting.Decision.GridZoom)
            return requireNotNull(page.zoom((decision as CommandRouting.Decision.GridZoom).cell))
        }
        val root = VoiceGrid.Page()
        for (first in listOf("第八格", "第八个", "8")) for (second in listOf("第二格", "第二个", "2")) {
            val a = zoom(root, first)
            val b = zoom(a, second)
            val c = zoom(b, "第三个")
            assertEquals(root.cell(8), a.area)
            assertEquals(a.cell(2), b.area)
            assertEquals(b.cell(3), c.area)
            assertSame(a, b.previous)
            assertSame(b, c.previous)
            assertEquals(.5f, b.target(null)!!.x, .000001f)
            assertEquals(17f/32f, b.target(null)!!.y, .000001f)
            val tap = plan("点击二") as CommandRouting.Decision.GridTapCell
            val press = plan("长按第二格") as CommandRouting.Decision.GridLongPress
            assertEquals(b.target(tap.cell), b.target(press.cell))
            assertEquals(65f/128f, b.target(tap.cell)!!.y, .000001f)
            assertNull(b.target(13))
            assertNull(b.zoom(13))
        }
    }

    @Test fun changesToDensityPreserveAllPreviousRegionsAndLimits() {
        fun layout(page: VoiceGrid.Page, word: String, wide: Boolean) =
            page.relayout((plan(word) as CommandRouting.Decision.LayoutGrid).request, wide)!!
        for (wide in listOf(false, true)) {
            val root = layout(VoiceGrid.Page(), "显示密集网格", wide)
            val part = root.zoom(40)!!
            for (word in listOf("显示密集网格", "网格密一点", "显示四列六行网格", "恢复网格")) {
                val changed = layout(part, word, wide)
                assertEquals(part.area, changed.area)
                val next = changed.zoom(2)!!
                assertSame(changed, next.previous)
                assertSame(root, next.previous!!.previous)
                assertEquals(40, root.shape.count)
                assertNull(root.previous)
                assertEquals(changed.cell(2), next.area)
            }
            var page = part
            repeat(4) { page = page.zoom(12)!! }
            assertNull(page.zoom(1))
            assertNotNull(page.target(1))
            repeat(5) { page = page.previous!! }
            assertSame(root, page)
        }
    }

    @Test fun labelsStayInsideTheirOwnCellsAfterRepeatedZoom() {
        // 用户设备为 1268×2756、520 dpi。旧测试漏掉了 8 → 2 之后数字和落点分离的问题。
        val phone = VoiceGrid.Page().zoom(8)!!.zoom(2)!!
        val drawing = GridDrawing(phone, 1268, 2756, 3.25f)
        assertTrue(drawing.compact)
        assertTrue(drawing.showNumbers)
        assertTrue(drawing.textSize >= 9 * 3.25f)
        assertTrue(GridDrawing(phone.zoom(3)!!, 1268, 2756, 3.25f).showNumbers)
        val tiny = phone.zoom(3)!!.zoom(1)!!
        val point = GridDrawing(tiny, 1268, 2756, 3.25f)
        assertFalse(point.showNumbers)
        assertNull(point.target(2))
        assertEquals(tiny.area, point.target(null))
        for ((width, height, density) in listOf(Triple(1268,2756,3.25f), Triple(1080,2400,2.625f),
                Triple(720,1280,2f), Triple(768,1024,1f))) {
            for ((w,h) in listOf(width to height, height to width)) {
                for (shape in listOf(VoiceGrid.DEFAULT, VoiceGrid(5,8), VoiceGrid(8,5), VoiceGrid(6,10),
                        VoiceGrid(10,6), VoiceGrid(4,6), VoiceGrid(9,10))) {
                    for (start in 1..shape.count) {
                        var p = VoiceGrid.Page(shape)
                        for (level in 1..VoiceGrid.MAX_LEVELS) {
                            val g = GridDrawing(p, w, h, density)
                            if (level <= 2) assertTrue(g.showNumbers)
                            var seen = 0
                            g.forEachLabel { n, x, y, cx, cy ->
                                val cell = p.target(n)!!
                                val rx = if (g.compact) g.textSize * .65f else g.half
                                val ry = if (g.compact) g.textSize * .56f else g.half
                                assertTrue(x - rx >= cell.left*w && x + rx <= cell.right*w)
                                assertTrue(y - ry >= cell.top*h && y + ry <= cell.bottom*h)
                                assertEquals(cell.x*w, cx, .001f)
                                assertEquals(cell.y*h, cy, .001f)
                                seen++
                            }
                            assertEquals(if (g.showNumbers) p.shape.count else 0, seen)
                            p = p.zoom(if (level == 1) start else 2) ?: break
                        }
                    }
                }
            }
        }
    }

    @Test fun quietGridRecoveryOnlyRefinesACompleteOrdinalOnTheSamePage() {
        val part = VoiceGrid.Page().zoom(8)!!
        for (word in listOf("第二个", "第二格", "第2格", "第十二哥")) {
            assertEquals(word, SoftCommand.recover("", matcher, grid = part) { word })
            assertFalse(SoftCommand.accept(word, matcher))
            assertFalse(SoftCommand.accept(word, matcher, first = "点", grid = part))
            assertNull(SoftCommand.recover("第八格", matcher, grid = part) { word })
        }
        for (word in listOf("第二次", "二", "第二", "二个", "点击二", "点击第二个", "长按第二格",
                "别点第二格", "第十三格", "我想第二个", "第0格")) {
            assertNull(word, SoftCommand.recover("", matcher, grid = part) { word })
        }
        var last = part
        repeat(4) { last = last.zoom(1)!! }
        assertNull(SoftCommand.recover("", matcher, grid = last) { "第二格" })
        val bound = CommandMatcher.fromJson(File("src/main/assets/commands.json").readText(),
            listOf("第二个" to "go_home"))
        assertNull(SoftCommand.recover("", bound, grid = part) { "第二个" })
    }

    @Test fun densityFollowsScreenAndCustomRowsAreLiteral() {
        val dense = VoiceGrid(5, 8)
        assertEquals(dense, resolve("显示密集网格"))
        assertEquals(VoiceGrid(8, 5), resolve("加密网格", wide = true))
        assertEquals(VoiceGrid(6, 10), resolve("网格密一点", dense))
        assertEquals(VoiceGrid.DEFAULT, resolve("网格稀一点", dense))
        assertEquals(VoiceGrid(4, 6), resolve("显示四列六行的网格"))
        assertEquals(VoiceGrid(4, 6), resolve("示四列六行网格"))
        assertEquals(dense, resolve("加密王格"))
        assertEquals(dense, resolve("网革命一点"))
        assertEquals(VoiceGrid.DEFAULT, resolve("网格新一点", dense))
        assertEquals(dense, resolve("电视密集网格"))
        assertTrue(SoftCommand.accept("显示网格五列八行", matcher))
        for (s in listOf("显示网格五链八行", "显示网格五链发行", "显示网格五列发行")) {
            assertNull(resolve(s))
            assertFalse(SoftCommand.accept(s, matcher))
        }
        assertEquals(VoiceGrid(4, 6), resolve("显示网格6行4列"))
        assertEquals(VoiceGrid(4, 6), resolve("显示六行四列网格", wide = true))
        assertEquals(VoiceGrid(6, 4), resolve("显示六列网格"))
        assertEquals(VoiceGrid(3, 10), resolve("显示十行网格"))
        for (s in listOf("显示0列网格","显示11行网格","显示四行三行网格","显示10列10行网格")) assertNull(resolve(s))
        assertNull(VoiceGrid.parse("密一点", false))
    }

    @Test fun everyVisibleCellSharesTheSamePointAcrossDrawingZoomAndTap() {
        var cells = 0
        for (c in 2..10) for (r in 2..10) {
            if (c*r > VoiceGrid.MAX_CELLS) continue
            val root = VoiceGrid.Page(VoiceGrid(c,r))
            assertNull(root.zoom(0))
            assertNull(root.zoom(c*r+1))
            for (n in 1..c*r) {
                val cell = root.cell(n)
                val child = requireNotNull(root.zoom(n))
                val tap = VoiceControlService.gridCellCenterNormalized(n,c,r)
                assertEquals(((n-1)%c + .5f)/c, cell.x, .000001f)
                assertEquals(((n-1)/c + .5f)/r, cell.y, .000001f)
                assertEquals(cell.x to cell.y, tap)
                assertEquals(cell, child.area)
                assertEquals(12, child.shape.count)
                assertEquals(cell.left, child.cell(1).left, .000001f)
                assertEquals(cell.bottom, child.cell(12).bottom, .000001f)
                cells++
            }
        }
        assertEquals(2816, cells)
    }

    @Test fun operationModeNeverLeaksIntoDictation() {
        for (s in listOf("密一点", "显示密集网格", "显示5列8行网格", "加密网格", "点击四十")) {
            assertEquals(CommandRouting.DictationContentDecision.InsertText(s), CommandRouting.planDictationContent(s))
        }
        assertEquals(CommandRouting.Decision.GridTapCell(40), plan("轻点四十"))
        assertEquals(CommandRouting.Decision.GridZoom(40), plan("四十"))
        assertEquals(CommandRouting.Decision.GridLongPress(40), plan("长按第40格"))
        assertFalse(plan("我有五个朋友") is CommandRouting.Decision.GridZoom)
        assertEquals("hide_grid", (plan("隐藏网格") as CommandRouting.Decision.DispatchCommand).action)
        for (word in listOf("闭网格", "封闭网格", "藏网格"))
            assertEquals("hide_grid", (plan(word) as CommandRouting.Decision.DispatchCommand).action)
        assertTrue(matcher.lacksVolumeEvidence("和心一点", requireNotNull(matcher.matchFuzzy("和心一点"))))
        assertEquals("show_grid", (plan("显示网格") as CommandRouting.Decision.DispatchCommand).action)
        assertEquals("grid_back", (plan("退回") as CommandRouting.Decision.DispatchCommand).action)
        assertTrue(CustomBindings.isValidAction("grid_tap_40"))
        assertFalse(CustomBindings.isValidAction("grid_tap_91"))
    }
}

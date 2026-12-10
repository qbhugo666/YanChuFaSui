package com.voicecontrol.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HybridShortcutTest {
    private val page = StepPage("example.chat", 1, "Root", "content", "example.chat.Messages")
    private val window = FractionBox(0.0, 0.0, 1.0, 1.0)
    private val box = FractionBox(.10, .20, .50, .45)
    private val button = StepTarget(page, "id/open", "发现", "打开", "Button", box, window, false, "id/nav")
    private val other = button.copy(id = "id/settings", text = "设置")
    private val field = button.copy(id = "id/editor", text = "", desc = "", kind = "EditText")
    private val list = button.copy(id = "id/list", text = "", desc = "", kind = "List", box = window)
    private fun p(x: Double, ms: Long, y: Double = .3) = TracePoint(x, y, ms)
    private fun spans(vararg points: TracePoint) = GestureTiming.strokes(points.toList(), 1000, 2000, 5f)
    private fun action(vararg points: TracePoint) = RecordedAction(RecordedKind.GESTURE, button, points.toList())

    @Test fun spokenControlsAreConsumedDuringDemonstrationEvenWithAnEditorOpen() {
        val controls = mutableListOf<RecorderControl>()
        val dictated = mutableListOf<String>()
        fun speak(text: String, active: Boolean = true) {
            if (RecorderControl.consume(text, active, controls::add)) return
            dictated += text
        }
        listOf("暂停", "继续录制", "单步精准手势", "完成").forEach { speak(it) }
        assertEquals(listOf(RecorderControl.PAUSE, RecorderControl.RESUME, RecorderControl.PRECISION, RecorderControl.FINISH), controls)
        assertTrue(dictated.isEmpty())
        speak("我已经完成了")
        speak("完成", active = false)
        assertEquals(listOf("我已经完成了", "完成"), dictated)
    }

    @Test fun controlAliasesAndOrdinaryButtonsRemainDistinct() {
        assertEquals(RecorderControl.START, RecorderControl.parse("开始录制"))
        assertEquals(RecorderControl.PAUSE, RecorderControl.parse(" 暂停录制 "))
        assertEquals(RecorderControl.RESUME, RecorderControl.parse("恢复录制"))
        assertEquals(RecorderControl.PRECISION, RecorderControl.parse("定点手势"))
        assertEquals(RecorderControl.CANCEL, RecorderControl.parse("取消精准手势"))
        assertEquals(RecorderControl.FINISH, RecorderControl.parse("完成录制"))
        assertNull(RecorderControl.parse("点击完成"))
        assertNull(RecorderControl.parse("请暂停一下"))
    }

    @Test fun ordinaryTapAndLongPressAreEachOneStroke() {
        assertEquals(1, spans(p(.3, 0), p(.3, 50)).size)
        val hold = spans(p(.3, 0), p(.301, 400), p(.3, 1200)).single()
        assertEquals(1200L, hold.last().ms)
        assertEquals(hold.first().x, hold.last().x, 0.0)
    }

    @Test fun smoothSlowSparseAndCurvedDragsStayOneStroke() {
        val dense = (0..90).map { p(.1 + .0009 * it, it * 80L) }
        assertEquals(dense, GestureTiming.strokes(dense, 1000, 2000, 5f).single())
        val sparse = listOf(p(.1, 0), p(.2, 650, .4), p(.6, 1600, .55))
        assertEquals(sparse, GestureTiming.strokes(sparse, 1000, 2000, 5f).single())
        assertEquals(1, spans(p(.1, 0), p(.3, 200), p(.3, 360), p(.6, 850)).size)
    }

    @Test fun actualPauseKeepsContactAndDurationBetweenTheMoves() {
        val strokes = spans(p(.1, 0), p(.3, 170), p(.3, 570), p(.6, 750))
        assertEquals(3, strokes.size)
        assertEquals(400L, strokes[1].last().ms - strokes[1].first().ms)
        assertEquals(strokes[0].last(), strokes[1].first())
        assertEquals(strokes[1].last(), strokes[2].first())
        assertEquals(750L, strokes.sumOf { it.last().ms - it.first().ms })
    }

    @Test fun pointerCanHoldBeforeOrAfterTravelling() {
        assertEquals(2, spans(p(.1, 0), p(.1, 600), p(.5, 900)).size)
        assertEquals(2, spans(p(.1, 0), p(.5, 210), p(.5, 890)).size)
    }

    @Test fun delayedOrBatchedMovementIsNotMistakenForAStationaryFinger() {
        val a = p(.2, 30)
        assertNull(GestureTiming.observedHold(a, p(.5, 500), 350, 1000, 2000, 12))
        assertNull(GestureTiming.observedHold(a, p(.202, 500), 550, 1000, 2000, 12))
        assertNull(GestureTiming.observedHold(a, p(.202, 500), null, 1000, 2000, 12))
        assertEquals(p(.2, 499), GestureTiming.observedHold(a, p(.202, 500), 330, 1000, 2000, 12))
    }

    @Test fun staleOrRepeatedPreciseCallbacksCannotDispatchOrCommitTwice() {
        val gate = PrecisionGate()
        gate.reset()
        val first = gate.ticket
        assertTrue(gate.startRelay(first))
        assertFalse(gate.accepting(first))
        assertFalse(gate.startRelay(first))
        gate.reset()
        assertFalse(gate.relaying(first))
        assertFalse(gate.startRelay(first))
        assertTrue(gate.startRelay(gate.ticket))
    }

    @Test fun lateProxyClicksAreMatchedByTimeLocationAndPageAndSpentOnce() {
        val echo = GestureEcho(action(p(.3, 0), p(.3, 60)), 1000, 1060)
        assertFalse(echo.click(button.copy(page = page.copy(owner = "other")), 1055))
        assertFalse(echo.click(button.copy(box = FractionBox(.5,.5,.7,.7)), 1055))
        assertTrue(echo.click(button, 1060))
        assertFalse(echo.click(button, 1070))
        assertFalse(GestureEcho(action(p(.3,0),p(.3,60)),1000,1060).click(button,1250))
    }

    @Test fun scrollEchoIgnoresOnlyTheTailOfTheSameGesture() {
        val echo = GestureEcho(action(p(.3, 0), p(.1, 100)), 400, 500)
        assertTrue(echo.scroll(list, 590, .2, 0.0))
        assertFalse(echo.scroll(list, 615, -.2, 0.0))
        assertFalse(echo.scroll(list, 615, 0.0, .1))
        assertFalse(echo.scroll(list, 900, .3, 0.0))
    }

    @Test fun editBurstIsSavedOnceAndOnlyFromItsOriginalFieldContent() {
        val output = mutableListOf<RecordedAction>()
        val buffer = ShortcutEventBuffer(output::add)
        buffer.text(field, "大家", "大家好")
        buffer.text(field, "大家好", "大家好呀")
        assertTrue(buffer.pending)
        buffer.flush()
        buffer.flush()
        val edit = output.single().edit!!
        assertEquals("好呀", edit.inserted)
        assertEquals("大家好呀", edit.applyTo("大家"))
        assertNull(edit.applyTo("其他"))
        assertFalse(buffer.pending)
    }

    @Test fun typingThenUndoingAddsNoStepAndFinishFlushesTheFinalField() {
        val rows = mutableListOf<RecordedAction>()
        val buffer = ShortcutEventBuffer(rows::add)
        buffer.text(field, "", "草稿")
        buffer.text(field, "草稿", "")
        buffer.focus(other)
        assertTrue(rows.isEmpty())
        buffer.text(field, "你好", "你薅")
        buffer.flush()
        assertEquals("你薅", rows.single().edit!!.applyTo("你好"))
        assertNull(rows.single().edit!!.applyTo("好好"))
    }

    @Test fun differentFieldsAndOppositeScrollDirectionsKeepTheirOrder() {
        val rows = mutableListOf<RecordedAction>()
        val buffer = ShortcutEventBuffer(rows::add)
        buffer.text(field, "", "一")
        buffer.text(field.copy(id = "id/next"), "", "二")
        buffer.scroll(list, 0.0, .3)
        buffer.scroll(list, 0.0, .2)
        buffer.scroll(list, 0.0, -.1)
        buffer.flush()
        assertEquals(listOf(RecordedKind.INPUT, RecordedKind.INPUT, RecordedKind.SCROLL, RecordedKind.SCROLL), rows.map { it.kind })
        assertEquals(.5, rows[2].dy, .0001)
        assertEquals(-.1, rows[3].dy, .0001)
        buffer.reset()
        assertFalse(buffer.pending)
    }

    @Test fun longNativeScrollKeepsMoreThanOneViewportOfDistance() {
        val scroll = RecordedAction(RecordedKind.SCROLL, list, dy = 2.0)
        assertEquals(3, scroll.scrollStrokes())
        assertEquals("swipe_up", RecordedAction.scrollCommand(scroll.dx, scroll.dy))
        assertEquals(0, scroll.copy(dy = 500.0).scrollStrokes())
    }

    @Test fun bothEndsFollowTheirControlsWithoutTurningAHoldIntoMotion() {
        val end = other.copy(box = FractionBox(.6, .2, .8, .45))
        val gesture = action(p(.2, 0), p(.4, 100), p(.4, 460), p(.7, 550)).copy(endpoint = end)
        val result = gesture.retargetPath(FractionBox(.2,.2,.6,.45), FractionBox(.65,.2,.85,.45))!!
        assertEquals(.3, result.first().x, 1e-8)
        assertEquals(.75, result.last().x, 1e-8)
        assertEquals(result[1].x, result[2].x, 0.0)
        assertEquals(3, GestureTiming.strokes(result, 1000, 2000, 4f).size)
    }

    @Test fun recordingRestoresSemanticsGeometryEditsPageGuardsAndLegacySteps() {
        val gesture = action(p(.2,0),p(.3,200),p(.3,600),p(.4,800)).copy(endpoint = other)
        val rows = listOf(ShortcutStep.Checked(ShortcutStep.Captured(gesture), page.copy(activity = "Second")),
            ShortcutStep.Captured(RecordedAction(RecordedKind.INPUT, field, edit = RecordedInput.between("", "你好"))),
            ShortcutStep.OpenApp("example/.Main", "聊天", button), ShortcutStep.Tap("旧按钮","example.chat"))
        val demo = VoiceShortcut("看看动态", "", "", rows)
        assertEquals(demo, VoiceShortcut.decode(demo.encode()))
        assertEquals(2, JSONObject(demo.encode()).getInt("schemaVersion"))
        val old = """{"name":"旧操作","app":"聊天","component":"chat/.Main","steps":[["tap","发现"]]}"""
        assertEquals("发现", (VoiceShortcut.decode(old)!!.steps.single() as ShortcutStep.Tap).label)
        assertNull(VoiceShortcut.decode(JSONObject(demo.encode()).put("schemaVersion", 999).toString()))
    }

    @Test fun mismatchingPageOrAnotherLabelCannotPassAsTheRecordedTarget() {
        assertFalse(page.matches(page.copy(owner = "another")))
        assertFalse(page.matches(page.copy(activity = "Login")))
        assertFalse(button.labelsAgree(button.copy(text = "")))
        assertFalse(button.labelsAgree(button.copy(desc = "其他用途")))
        assertTrue(button.labelsAgree(button))
    }
}

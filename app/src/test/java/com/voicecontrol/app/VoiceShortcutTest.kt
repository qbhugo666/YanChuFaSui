package com.voicecontrol.app

import org.junit.Assert.*
import org.junit.Test

class VoiceShortcutTest {
    @Test fun launcherScrollRecordsTheFingerDirectionOncePerMovement() {
        val swipe = DemoHomeSwipe()
        assertNull(swipe.observe(-1, -1, 100, 8))
        assertNull(swipe.observe(3, 15, 150, 8))
        assertNull(swipe.observe(5, 0, 200, 8))
        assertEquals("swipe_left", swipe.observe(5, 0, 230, 8))
        assertNull(swipe.observe(90, 0, 280, 8))
        assertEquals("swipe_right", swipe.observe(-100, 0, 390, 8))
        assertEquals("swipe_right", swipe.observe(-100, 0, 900, 8))
        swipe.ignoreThrough(1600, 1)
        assertNull(swipe.observe(60, 0, 1550, 8))
        assertEquals("swipe_right", swipe.observe(-60, 0, 1551, 8))
        swipe.reset()
        assertEquals("swipe_left", swipe.observe(60, 0, 1551, 8))
    }
    @Test fun upperRightPullIsPortableAndDoesNotCaptureAnOrdinaryListSwipe() {
        val pull = ShortcutStep.edgePull(900, 6, 895, 700, 1080, 2400, 60)
        assertEquals(ShortcutStep.PullShade(true), pull)
        assertNull(ShortcutStep.edgePull(900, 130, 895, 700, 1080, 2400, 60))
        assertNull(ShortcutStep.edgePull(900, 6, 200, 400, 1080, 2400, 60))
        val saved = VoiceShortcut("打开面板", "", "", listOf(pull!!))
        assertEquals(saved, VoiceShortcut.decode(saved.encode()))
    }
    @Test fun unnamedDraftCanStartAnywhereAndRecordAcrossWindows() {
        val steps = listOf(ShortcutStep.System(ShortcutStep.SystemAction.NOTIFICATIONS),
            ShortcutStep.ButtonAt("com.android.systemui", "", "ImageButton", 35, 82, 1080, 2400),
            ShortcutStep.System(ShortcutStep.SystemAction.HOME), ShortcutStep.OpenApp("chat/.Main", "聊天"),
            ShortcutStep.Tap("发现", "chat"), ShortcutStep.Swipe("swipe_up", "chat"))
        val draft = VoiceShortcut("", "", "", steps)
        assertEquals(draft, VoiceShortcut.decode(draft.encode(), draft = true))
        assertNull(VoiceShortcut.decode(draft.encode()))
        val saved = draft.copy(name = "看看动态")
        assertEquals(saved, VoiceShortcut.decode(saved.encode()))
        assertNull(steps.first().ownerOr(null))
        assertEquals("com.android.systemui", steps[1].ownerOr(null))
        assertEquals("chat", steps.last().ownerOr(null))
    }
    @Test fun oldAppBoundTapKeepsItsOwnerWhenUserChangesStartingPoint() {
        val legacy = """{"name":"看看动态","app":"聊天","component":"chat/.Main","steps":[["tap","发现"]]}"""
        val old = VoiceShortcut.decode(legacy)!!
        val changed = old.withStart("桌面", VoiceShortcut.HOME)
        assertEquals(changed, VoiceShortcut.decode(changed.encode()))
        assertEquals("chat", changed.steps.single().ownerOr(null))
    }
    @Test fun voiceTapAndItsClickEventRecordOnceWithoutDroppingUnrelatedTaps() {
        val tap = DemonstratedTap("发现", 100, 200, 5_000)
        assertTrue(tap.isReceipt(5_120, true, ""))
        assertTrue(tap.isReceipt(5_140, null, "发现"))
        assertFalse(tap.isReceipt(5_150, false, "发现"))
        assertFalse(tap.isReceipt(5_150, null, "朋友圈"))
        assertFalse(tap.isReceipt(7_000, true, "发现"))
    }
    @Test fun recordedStepsSurviveEditingAndStorage() {
        val tap = ShortcutStep.Tap("发现")
        val drag = ShortcutStep.Drag(120, 400, 700, 401, 1080, 2400, "slider")
        val saved = VoiceShortcut("看看动态", "示范应用", "example/.Main", listOf(tap, drag))
        val draft = saved.copy(steps = saved.steps.reversed().dropLast(1))
        assertEquals(draft, VoiceShortcut.decode(draft.encode()))
        assertEquals(listOf(tap, drag), VoiceShortcut.decode(saved.encode())?.steps)
    }
    @Test fun corruptOrOffScreenGesturesNeverBecomeAnotherAction() {
        val drag = ShortcutStep.Drag(120, 400, 1080, 400, 1080, 2400, "slider")
        assertFalse(drag.valid())
        assertNull(VoiceShortcut.decode(VoiceShortcut("音量", "设置", "test/.A", listOf(drag)).encode()))
        assertNull(VoiceShortcut.decode("{"))
        assertFalse(VoiceShortcut.validName("退出后打开"))
    }
    @Test fun waitsThroughAnAdAndMovingButtonsAndNeverDoubleTaps() {
        val gate = ShortcutStepGate(0)
        val wait = ShortcutStepGate.Decision.WAIT
        assertEquals(wait, gate.observe(null, 2_000))
        assertEquals(wait, gate.observe(200 to 700, 2_500))
        assertEquals(wait, gate.observe(200 to 710, 2_750))
        assertEquals(ShortcutStepGate.Decision.READY, gate.observe(200 to 710, 3_000))
        gate.dispatched()
        assertEquals(ShortcutStepGate.Decision.IN_FLIGHT, gate.observe(200 to 710, 4_000))
        assertEquals(ShortcutStepGate.Decision.TIMEOUT, gate.observe(200 to 710, 15_000))
    }
    @Test fun vanishedButtonAndRateLimitRequireNewObservations() {
        val gate = ShortcutStepGate(100)
        val point = 1 to 2
        gate.observe(point, 500)
        gate.observe(null, 700)
        assertEquals(ShortcutStepGate.Decision.WAIT, gate.observe(point, 900))
        gate.invalidate()
        assertEquals(ShortcutStepGate.Decision.WAIT, gate.observe(point, 10_000))
        assertEquals(ShortcutStepGate.Decision.TIMEOUT, gate.observe(point, 15_100))
    }
}

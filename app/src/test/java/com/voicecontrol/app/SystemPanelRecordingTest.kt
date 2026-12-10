package com.voicecontrol.app

import com.voicecontrol.app.ShortcutStep.SystemAction
import org.junit.Assert.*
import org.junit.Test

class SystemPanelRecordingTest {
    private val controls = PanelScene.Open(SystemAction.CONTROLS, 12)
    private val notifications = PanelScene.Open(SystemAction.NOTIFICATIONS, 8)

    private fun drawer() = SystemPanelEvidence("NotificationShade").apply {
        node("notification_stack_scroller", "NotificationStackScrollLayout", .16, 1.0)
        node("clear_all", "ImageButton", .83, .91)
    }

    private fun controlCenter() = SystemPanelEvidence("控制中心").apply {
        node("control_center_panel", "FrameLayout", 0.0, 1.0)
        node("brightness_slider", "SeekBar", .35, .64)
        node("volume_slider", "SeekBar", .35, .64)
    }

    @Test fun recordedHyperOsAccessibilityTreeAddsOneControlCenterStep() {
        // The full-screen system window on the phone is shared with notifications.
        val e = SystemPanelEvidence(null)
        val sample = requireNotNull(javaClass.getResource("/system-panels/hyperos-control-center.tsv"))
        sample.readText().lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.forEach { line ->
            val c = line.split('\t')
            val id = c[0].takeUnless { it == "-" }.orEmpty()
            val cls = c[1]
            val top = c[2].toDouble() / 2756
            val bottom = c[3].toDouble() / 2756
            e.node(id, cls, top, bottom)
            val slider = cls.endsWith("SeekBar") || c[6] == "1"
            if (c[4] == "1" || c[5] == "1" || slider)
                e.control(c[7].takeUnless { it == "-" }, slider, (top + bottom) / 2)
        }
        val scene = SystemPanelLayout.windowScene("com.android.systemui", true, 12, true,
            "android.widget.FrameLayout", "com.android.systemui:id/legacy_window_root") { e.action(true) }
        assertEquals(controls, scene)
        val r = Recording()
        repeat(5) { r.event(requireNotNull(scene)); r.advance(100) }
        assertEquals(listOf(SystemAction.CONTROLS), r.steps)
    }

    private fun anonymousSwitches(e: SystemPanelEvidence) {
        e.node("", "android.widget.Switch", .20, .30)
        e.node("", "android.widget.Switch", .66, .74)
    }

    @Test fun genericMixerAndCompactPanelDoNotBecomeControlCenter() {
        val e = SystemPanelEvidence(null)
        anonymousSwitches(e)
        e.node("slider", "android.widget.SeekBar", .33, .48)
        e.node("main_panel_container", "LinearLayout", 0.0, 1.0)
        assertNull(e.action(true)) // Full-screen mixer, no controls header.
        val compact = SystemPanelEvidence(null)
        anonymousSwitches(compact)
        compact.node("slider", "android.widget.SeekBar", .08, .13)
        compact.node("main_panel_container", "LinearLayout", 0.0, .19)
        compact.node("normal_control_center_status_bar", "FrameLayout", .02, .06)
        assertNull(compact.action(true))
    }

    @Test fun panelStructureNeedsAdjustableRangeAndMoreThanOneSwitch() {
        val e = SystemPanelEvidence(null)
        e.node("main_panel_container", "LinearLayout", 0.0, 1.0)
        e.node("control_center_status_bar", "FrameLayout", .09, .15)
        e.node("", "android.widget.Switch", .2, .3)
        e.node("slider", "android.widget.ProgressBar", .3, .5, adjustable = false)
        assertNull(e.action(true))
        e.node("slider", "android.view.View", .3, .5, adjustable = true)
        assertNull(e.action(true))
        e.node("", "android.widget.ToggleButton", .6, .7)
        assertEquals(SystemAction.CONTROLS, e.action(false))
    }

    @Test fun unnamedSliderAndSwitchesCannotOverrideTheNotificationDrawerOrABanner() {
        fun controlsChrome(e: SystemPanelEvidence) {
            e.node("main_panel_container", "LinearLayout", 0.0, 1.0)
            e.node("normal_control_center_status_bar", "FrameLayout", .08, .15)
            e.node("slider", "android.widget.SeekBar", .3, .5)
            anonymousSwitches(e)
        }
        assertEquals(SystemAction.NOTIFICATIONS, drawer().also(::controlsChrome).action(true))
        val banner = SystemPanelEvidence("NotificationShade").also(::controlsChrome)
        banner.headsUp()
        assertNull(banner.action(true))
    }

    @Test fun expandedCentersHaveIndependentSystemActionsEvenIfLauncherRetainsFocus() {
        assertEquals(SystemAction.CONTROLS, controlCenter().action(false))
        assertEquals(SystemAction.NOTIFICATIONS, drawer().action(false))
        assertEquals(controls, SystemPanelLayout.windowScene("miui.systemui.plugin", true, 12, false, "FrameLayout", "") {
            controlCenter().action(false)
        })
    }

    @Test fun combinedShadeWithCompactQuickTilesStillMeansNotifications() {
        val e = drawer()
        e.node("qs_panel", "QSPanel", 0.0, .21)
        repeat(4) { e.node("qs_tile", "QSTileViewImpl", .09, .17) }
        assertEquals(SystemAction.NOTIFICATIONS, e.action(true))
        e.node("qs_pager", "PagedTileLayout", .22, .75)
        e.node("brightness_slider", "SeekBar", .12, .18)
        e.node("qs_tile", "QSTileViewImpl", .42, .52)
        assertEquals(SystemAction.CONTROLS, e.action(true))
    }

    @Test fun expandedTilesCanHaveOnlyAccessibilityLabelsAndNoResourceIds() {
        val e = SystemPanelEvidence(null)
        e.control("亮度，50%", true, .35)
        e.control("蓝牙，已开启", false, .42)
        e.control("蓝牙，已开启", false, .48)
        assertNull(e.action(true))
        e.control("WLAN, 已连接", false, .50)
        assertEquals(SystemAction.CONTROLS, e.action(false))
    }

    @Test fun emptyAndLocalizedNotificationDrawersCanOpenWithoutNotificationCards() {
        val empty = SystemPanelEvidence("NotificationShade")
        empty.node("notification_panel", "FrameLayout", .12, .93)
        empty.node("empty_shade_view", "EmptyShadeView", .38, .54)
        assertEquals(SystemAction.NOTIFICATIONS, empty.action(false))
        val named = SystemPanelEvidence(null)
        named.pane(SystemPanelLayout.title("通知中心"))
        named.node("notification_stack_scroller", "FrameLayout", .20, .92)
        assertEquals(SystemAction.NOTIFICATIONS, named.action(false))
    }

    @Test fun windowAreaRejectsWeChatBannerStatusBarAndFloatingVolumeSlider() {
        assertTrue(SystemPanelLayout.coversScreen(0, 52, 1080, 2100, 1080, 2400))
        assertFalse(SystemPanelLayout.coversScreen(0, 0, 1080, 330, 1080, 2400))
        assertFalse(SystemPanelLayout.coversScreen(915, 70, 1080, 1730, 1080, 2400))
        assertFalse(SystemPanelLayout.coversScreen(0, 0, 1080, 80, 1080, 2400))
        assertTrue(SystemPanelLayout.coversScreen(0, 0, 2400, 962, 2400, 1080))
    }

    @Test fun anonymousSharedWindowCanUseDeepDrawerContentButIgnoresOneTallBanner() {
        val e = SystemPanelEvidence("NotificationShade")
        e.notificationCard(.23, .55)
        assertNull(e.action(true))
        e.notificationCard(.60, .80)
        assertEquals(SystemAction.NOTIFICATIONS, e.action(false))
        e.headsUp()
        assertNull(e.action(true))
        val empty = SystemPanelEvidence("Notification shade")
        empty.emptyLabel("暂无通知", .14)
        assertNull(empty.action(true))
        empty.emptyLabel("暂无通知", .55)
        assertEquals(SystemAction.NOTIFICATIONS, empty.action(false))
    }

    @Test fun sharedFullscreenHostAndProjectedNotificationTextCannotProveExpansion() {
        val e = SystemPanelEvidence("NotificationShade")
        e.node("notification_stack_scroller", "NotificationStackScrollLayout", 0.0, 1.0)
        assertNull(e.action(true))
        e.node("qs_header", "QuickStatusBarHeader", 0.0, .14)
        e.headsUp()
        assertNull(e.action(true))
        assertTrue(SystemPanelLayout.notificationRow("status_bar_latest_event_content", "android.widget.FrameLayout"))
        assertTrue(SystemPanelLayout.notificationRow("", "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow"))
        assertNull(SystemPanelEvidence("控制中心").action(true))
    }

    @Test fun volumeDialogAndForgedWindowsNeverReadControlEvidence() {
        fun unexpected(): SystemAction? = error("untrusted or transient tree evaluated")
        assertTrue(SystemPanelLayout.transient("VolumeDialogImpl"))
        assertTrue(SystemPanelLayout.transient("Heads Up"))
        assertNull(SystemPanelLayout.windowScene("com.android.systemui", true, 4, true, "MiuiVolumeDialog", "", ::unexpected))
        assertNull(SystemPanelLayout.windowScene("com.android.systemui", true, 5, true, "FrameLayout", "id/heads_up_window", ::unexpected))
        assertEquals(PanelScene.Closed, SystemPanelLayout.windowScene("com.tencent.mm", false, 7, true, "", "", ::unexpected))
        assertEquals(PanelScene.Closed, SystemPanelLayout.windowScene("miui.systemui.plugin", false, 9, true, "", "", ::unexpected))
        assertEquals(PanelScene.Unknown, SystemPanelLayout.windowScene(null, true, 10, true, "", "", ::unexpected))
        assertNull(SystemPanelEvidence("音量").apply { node("volume_slider", "SeekBar", .1, .8) }.action(true))
    }

    // Use the same delayed reads and transition logic as the accessibility service. Run without wall-clock sleeps.
    private class Recording(initial: PanelScene = PanelScene.Closed) {
        var now = 0L
        var scene = initial
        val steps = mutableListOf<SystemAction>()
        var reads = 0
        val transitions = PanelTransitions().apply { start(initial) }
        private val scheduled = mutableMapOf<Runnable, Long>()
        val checks = PanelChecks({ r, delay -> scheduled[r] = now + delay }, { r -> scheduled.remove(r) }, ::read)
        private fun read(immediate: Boolean) {
            reads++
            transitions.observe(scene, now, immediate)?.let(steps::add)
            if (transitions.confirming) checks.confirm()
        }
        fun event(next: PanelScene) { scene = next; checks.request() }
        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val entry = scheduled.minByOrNull { it.value } ?: break
                if (entry.value > end) break
                now = entry.value
                scheduled.remove(entry.key)
                entry.key.run()
            }
            now = end
        }
        fun voice(action: SystemAction) {
            steps.add(action)
            transitions.alreadyRecorded(action, now)
            checks.request()
        }
    }

    @Test fun manualPullsRecordOneStepEachAndNoPeriodicReadsAfterwards() {
        val r = Recording()
        repeat(30) { r.event(controls) }
        r.advance(260)
        r.event(PanelScene.Closed)
        r.advance(250)
        r.event(notifications)
        r.advance(260)
        repeat(12) { r.event(notifications) }
        r.advance(300)
        assertEquals(listOf(SystemAction.CONTROLS, SystemAction.NOTIFICATIONS), r.steps)
        assertTrue(r.reads <= 8)
        val reads = r.reads
        r.advance(60_000)
        assertEquals(reads, r.reads)
    }

    @Test fun bannerAndVolumeOverAnAlreadyOpenDrawerDoNotRearmIt() {
        val r = Recording()
        r.event(notifications); r.advance(260)
        r.event(PanelScene.Unknown); r.advance(2100)
        r.event(notifications.copy(windowId = 15)); r.advance(300)
        assertEquals(listOf(SystemAction.NOTIFICATIONS), r.steps)
        val fromHome = Recording()
        fromHome.event(PanelScene.Unknown); fromHome.advance(350)
        fromHome.event(PanelScene.Closed); fromHome.advance(350)
        assertTrue(fromHome.steps.isEmpty())
    }

    @Test fun observingClosedRearmsRapidReopenAndDirectPanelSwitch() {
        val r = Recording()
        r.event(controls); r.advance(190)
        r.event(PanelScene.Closed); r.advance(180)
        r.event(controls); r.advance(300)
        r.event(notifications); r.advance(300)
        assertEquals(listOf(SystemAction.CONTROLS, SystemAction.CONTROLS, SystemAction.NOTIFICATIONS), r.steps)
    }

    @Test fun oneBackgroundFrameWhileAHeadsUpWindowIsBeingReplacedDoesNotRecordAnotherPull() {
        val r = Recording()
        r.event(notifications); r.advance(320)
        r.event(PanelScene.Closed); r.advance(70)
        r.event(notifications); r.advance(350)
        assertEquals(listOf(SystemAction.NOTIFICATIONS), r.steps)
        r.transitions.observe(PanelScene.Closed, r.now, immediate = true) // confirmed removal of the open window
        r.event(notifications); r.advance(280)
        assertEquals(2, r.steps.size)
    }

    @Test fun firstAnimationFrameDoesNotRecordTheWrongPanelAndLateContentCanFinishIt() {
        val r = Recording()
        r.event(notifications); r.advance(70)
        r.event(controls); r.advance(300)
        assertEquals(listOf(SystemAction.CONTROLS), r.steps)
        val late = Recording()
        late.event(PanelScene.Unknown); late.advance(100)
        late.scene = notifications  // The final tree becomes readable without another event.
        late.advance(400)
        assertEquals(listOf(SystemAction.NOTIFICATIONS), late.steps)
    }

    @Test fun slowVoiceResultAndItsIntermediateWindowOnlyUseTheSpokenStep() {
        val r = Recording()
        r.voice(SystemAction.CONTROLS)
        r.event(notifications); r.advance(350)
        r.event(PanelScene.Unknown); r.advance(2400)
        r.event(controls); r.advance(350)
        r.event(controls); r.advance(300)
        assertEquals(listOf(SystemAction.CONTROLS), r.steps)
        r.event(PanelScene.Closed); r.advance(280)
        r.event(controls); r.advance(280)
        assertEquals(2, r.steps.size)
    }

    @Test fun voiceSwitchFromAnAlreadyOpenPanelSurvivesInterveningClosedSnapshot() {
        val r = Recording(notifications)
        r.voice(SystemAction.CONTROLS)
        r.event(PanelScene.Closed); r.advance(300)
        r.event(controls); r.advance(300)
        assertEquals(listOf(SystemAction.CONTROLS), r.steps)
    }

    @Test fun preciseHandoverClaimsOnlyTheDelayedResultAndRearmsAfterClosing() {
        for (first in listOf(controls, notifications)) {
            val r = Recording()
            r.transitions.alreadyRecorded(null, r.now)  // the recorder has stored the precise stroke
            r.event(PanelScene.Closed); r.advance(300)
            r.event(first); r.advance(300)
            assertTrue(r.steps.isEmpty())
            r.event(PanelScene.Closed); r.advance(300)
            r.event(first); r.advance(300)
            assertEquals(listOf(first.action), r.steps)
        }
    }

    @Test fun unsuccessfulPrecisionPullDoesNotClaimAnUnrelatedLaterOpening() {
        val r = Recording()
        r.transitions.alreadyRecorded(null, r.now)
        r.event(PanelScene.Closed); r.advance(3000)
        r.event(notifications); r.advance(300)
        assertEquals(listOf(SystemAction.NOTIFICATIONS), r.steps)
    }

    @Test fun shortPreciseFlicksOnEitherSideAreRecognizedAsPriorGestures() {
        for (x in listOf(.08, .92)) assertTrue(SystemPanelLayout.possibleEdgePull(
            TracePoint(x, .01, 0), TracePoint(x, .055, 64), 2400, 90, 18))
        assertFalse(SystemPanelLayout.possibleEdgePull(TracePoint(.8,.3,0), TracePoint(.8,.7,200), 2400, 90, 18))
        assertFalse(SystemPanelLayout.possibleEdgePull(TracePoint(.1,.01,0), TracePoint(.9,.01,100), 2400, 90, 18))
    }

    @Test fun beginOrResumeInsideAPanelDoesNotCreateAStep() {
        val r = Recording(controls)
        r.event(controls); r.advance(400)
        r.transitions.start(PanelScene.Unknown)
        r.event(notifications); r.advance(400)
        assertTrue(r.steps.isEmpty())
        r.event(PanelScene.Closed); r.advance(300)
        r.event(notifications); r.advance(300)
        assertEquals(1, r.steps.size)
    }

    @Test fun finishingBeforeTimerCommitsOneVerifiedStepAndPauseCancelsFurtherReads() {
        val r = Recording()
        r.event(controls); r.advance(65)
        r.checks.flush()
        assertEquals(listOf(SystemAction.CONTROLS), r.steps)
        r.event(notifications); r.checks.cancel()
        val reads = r.reads
        r.advance(2000)
        assertEquals(reads, r.reads)
        assertEquals(1, r.steps.size)
    }

    @Test fun animationScrollIsExcludedButEstablishedNotificationListStillScrolls() {
        val r = Recording()
        assertTrue(SystemPanelLayout.shadeScroller("notification_stack_scroller", "FrameLayout"))
        assertFalse(SystemPanelLayout.shadeScroller("my_list", "RecyclerView"))
        assertTrue(r.transitions.openingScroll(8, 0))
        r.event(notifications); r.advance(200)
        assertTrue(r.transitions.openingScroll(8, 30)) // late delivery of an animation event
        assertTrue(r.transitions.openingScroll(8, 200))
        r.advance(300)
        assertFalse(r.transitions.openingScroll(8, r.now))
    }

    @Test fun savedPanelStepsUseTheExistingGlobalActionsWithoutAnAppOrCoordinates() {
        val steps = listOf(controls, notifications).map { ShortcutStep.System(it.action) }
        val shortcut = VoiceShortcut("面板测试", "", "", steps)
        val saved = VoiceShortcut.decode(shortcut.encode())!!.steps.map { it as ShortcutStep.System }
        assertEquals(listOf("show_quick_settings", "show_notifications"), saved.map { it.action.command })
        assertEquals(listOf("打开控制中心", "打开通知中心"), saved.map { it.title() })
        assertTrue(saved.all { it.ownerOr("com.miui.home") == null })
    }
}

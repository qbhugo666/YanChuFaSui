package com.voicecontrol.app

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ShortcutMaintenanceTest {
    private val app = ShortcutStep.OpenApp("settings/.Main", "设置")
    private val tap = ShortcutStep.Tap("无线网络", "settings")
    private val settings = RecorderPage("settings.Main", 3, "设置")
    private val wifi = RecorderPage("settings.Sub", 4, "无线网络")
    private val bluetooth = RecorderPage("settings.Sub", 4, "蓝牙")
    private val window = FractionBox(0.0, 0.0, 1.0, 1.0)
    private val target = StepTarget(StepPage("settings",1,"Root","root"), "id/volume", "", "音量",
        "SeekBar", FractionBox(.1,.2,.8,.3), window, false, range = true)

    // The Android store can only see a staged edit after apply(), as on a phone.
    internal class Preferences {
        val data = mutableMapOf<String,String>()
        var writes = 0
        private inline fun <reified T> proxy(crossinline call: (String, Array<out Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
                call(method.name, args ?: emptyArray())
            } as T
        private fun editor(): SharedPreferences.Editor {
            val changes = mutableMapOf<String,String?>()
            lateinit var edit: SharedPreferences.Editor
            edit = proxy { op, args ->
                when (op) {
                    "putString" -> { changes[args[0] as String] = args[1] as String?; edit }
                    "remove" -> { changes[args[0] as String] = null; edit }
                    "apply" -> {
                        for ((k,v) in changes) if (v == null) data.remove(k) else data[k] = v
                        writes++
                        null
                    }
                    else -> error(op)
                }
            }
            return edit
        }
        fun prefs() = proxy<SharedPreferences> { op, args ->
            when (op) {
                "edit" -> editor()
                "contains" -> args[0] in data
                "getString" -> data[args[0]] ?: args[1]
                "getAll" -> data.toMap()
                else -> error(op)
            }
        }
        fun store() = ShortcutStore(prefs()) { setOf("返回", "执行备用") }
    }

    @Test fun savedNavigationKeepsItsStrictModeAndOldTextTapsStayOrdinary() {
        val step = ShortcutStep.Tap("发现", "app", navigation = true)
        val value = VoiceShortcut("找朋友", "", "", listOf(step, tap))
        val encoded = value.encode()
        val rows = JSONObject(encoded).getJSONArray("steps")
        assertEquals("navigation", rows.getJSONArray(0).getString(0))
        assertEquals("tap", rows.getJSONArray(1).getString(0))
        assertEquals(value, VoiceShortcut.decode(encoded))
        assertNull(VoiceShortcut.decode(encoded.replace("发现", "图标")))
        assertNull(VoiceShortcut.decode(encoded.replace("发现", "发送")))
        val old = """{"name":"原口令","app":"","component":"","steps":[["tap","图标"]]}"""
        assertEquals(listOf(ShortcutStep.Tap("图标")), VoiceShortcut.decode(old)?.steps)
    }

    @Test fun navigationNeedsExactlyOneApprovedNameInTheSameApp() {
        val step = ShortcutStep.Tap("发现", "app", navigation = true)
        val hit = LabNavigator.Target(4, "发现", 150, 200)
        val screen = LabNavigator.Screen("page", "app", listOf(hit))
        assertEquals(hit, step.navigationTarget(screen))
        assertNull(step.copy(navigation = false).navigationTarget(screen))
        assertNull(step.navigationTarget(screen.copy(packageName = "other")))
        assertNull(step.navigationTarget(screen.copy(targets = listOf(hit, hit.copy(id = 5)))))
        assertNull(step.navigationTarget(screen.copy(targets = listOf(hit.copy(label = "发现更多")))))
        for (label in listOf("图标", "删除", "付款", "发现，按钮", "发现更多")) {
            val target = screen.copy(targets = listOf(hit.copy(label = label)))
            assertNull(step.copy(label = label).navigationTarget(target))
        }
    }

    @Test fun slowNavigationWaitsForTheSamePageAndTargetAndNeverExtendsTheDeadline() {
        val step = ShortcutStep.Tap("发现", "app", navigation = true)
        val hit = LabNavigator.Target(4, "发现", 150, 200)
        val page = LabNavigator.Screen("ready", "app", listOf(hit))
        val gate = ShortcutStepGate(0)
        fun tick(ms: Long, screen: LabNavigator.Screen?) = gate.observe(
            screen?.let(step::navigationTarget)?.let { it.x to it.y }, ms, screen)
        val wait = ShortcutStepGate.Decision.WAIT
        assertEquals(wait, tick(100, null))
        assertEquals(wait, tick(1_000, page.copy(targets = emptyList())))
        assertEquals(wait, tick(5_000, page.copy(fingerprint = "loading")))
        assertEquals(wait, tick(5_250, page))
        assertEquals(wait, tick(5_500, null))
        assertEquals(wait, tick(9_000, page))
        assertEquals(ShortcutStepGate.Decision.READY, tick(9_250, page.copy()))
        gate.dispatched()
        assertEquals(ShortcutStepGate.Decision.IN_FLIGHT, tick(10_000, page))
        assertEquals(ShortcutStepGate.Decision.TIMEOUT, tick(15_000, null))
        val missing = ShortcutStepGate(0)
        assertEquals(wait, missing.observe(null, 14_999))
        assertEquals(ShortcutStepGate.Decision.TIMEOUT, missing.observe(null, 15_000))
    }

    @Test fun addingNavigationNeverOverwritesTheEditorOrReservedCommands() {
        val prefs = Preferences()
        val store = prefs.store()
        val step = ShortcutStep.Tap("发现", "app", navigation = true)
        val value = VoiceShortcut("看看朋友", "应用", "app/.Main", listOf(step, step.copy(label = "朋友圈")))
        val draft = VoiceShortcut("看设置", "设置", app.component, listOf(tap))
        store.draft = draft
        assertNull(store.saveNavigation(value))
        assertEquals(value, store.get(value.name))
        assertEquals(draft, store.draft)
        val before = prefs.data.toMap()
        val writes = prefs.writes
        for (name in listOf(value.name, draft.name, "执行", "返回", "备用", "暂停录制", "云端听写", "小助手", "停止任务"))
            assertNotNull(name, store.saveNavigation(value.copy(name = name, steps = listOf(step))))
        for (steps in listOf(emptyList(), listOf(tap), listOf(step.copy(label = "图标")),
            listOf(step, step.copy(owner = "other")), listOf(step, app), List(25) { step }))
            assertNotNull(store.saveNavigation(value.copy(name = "看朋友", steps = steps)))
        assertNotNull(store.saveNavigation(value.copy(name = "看朋友", component = "other/.Main")))
        assertEquals(before, prefs.data)
        assertEquals(writes, prefs.writes)
        assertNull(store.saveNavigation(value.copy(name = "从当前页", app = "", component = "")))
        assertEquals(draft, store.draft)
    }

    @Test fun renameUpdatesSavedTriggerAndMatchingDraftTogetherWithoutLosingEdits() {
        val prefs = Preferences()
        val store = prefs.store()
        val original = VoiceShortcut("看设置", app.label, app.component, listOf(tap), true)
        store.save(original)
        val draft = original.copy(steps = original.steps + ShortcutStep.System(ShortcutStep.SystemAction.BACK, "settings"))
        store.draft = draft
        val before = prefs.writes
        assertNull(store.rename(original.name, "系统设置"))
        assertEquals(before + 1, prefs.writes)
        assertNull(store.get(original.name))
        assertEquals(original.copy(name = "系统设置"), store.get("系统设置"))
        assertEquals(draft.copy(name = "系统设置"), store.draft)
        assertEquals(store.get("系统设置"), ShortcutWords.resolve("之行系统设置", true, store::get))
        assertNull(ShortcutWords.resolve("执行看设置", true, store::get))
    }

    @Test fun renamingInListLeavesUnrelatedDraftAndRejectsReservedAndTakenNames() {
        val prefs = Preferences()
        val store = prefs.store()
        for (name in listOf("一号","二号")) store.save(VoiceShortcut(name, app.label, app.component, listOf(tap)))
        val draft = VoiceShortcut("", "", "", listOf(tap), true)
        store.draft = draft
        val snapshot = prefs.data.toMap()
        for (name in listOf("二号","返回","暂停录制","执行","退出精准手势","备用","","名 字")) {
            assertNotNull(store.nameError(name, "一号"))
            assertNotNull(store.rename("一号", name))
            assertEquals(snapshot, prefs.data)
        }
        assertNull(store.nameError("设置"))
        assertNull(store.rename("一号", "设置"))
        assertEquals(draft, store.draft)
        assertEquals(setOf("二号","设置"), store.names().toSet())
    }

    @Test fun onlyApprovedPrefixesAndExactSavedSuffixCanRun() {
        val saved = mapOf("设置" to 7, "设置闹钟" to 9)
        for (prefix in listOf("执行","直行","只行","之行","执型")) {
            assertEquals(7, ShortcutWords.resolve(prefix + "设置", true, saved::get))
            assertEquals(9, ShortcutWords.resolve(prefix + "设置闹钟", true, saved::get))
            for (suffix in listOf("", "设", "设置一下", "去设置", "设 置"))
                assertNull(ShortcutWords.resolve(prefix + suffix, true, saved::get))
        }
        for (other in listOf("先直行设置", "之型设置", "继续直行", "设置"))
            assertNull(ShortcutWords.resolve(other, true, saved::get))
    }

    @Test fun dictationKeepsLiteralWordsAndNeverEvenLooksUpAShortcut() {
        for (heard in listOf("ordinary", "dictation", "capture", "long_press_standby"))
            for (now in listOf("ordinary","dictation","capture","long_press_standby")) {
                val normal = ShortcutWords.ordinary(heard, now)
                assertEquals(heard == "ordinary" && now == "ordinary", normal)
                if (!normal) assertNull(ShortcutWords.resolve<String>("直行设置", normal) { error("input queried store") })
            }
        val dictation = java.io.File("src/main/assets/dictation_terms.tsv").useLines(block = DictationTerms::fromLines)
        for (text in listOf("直行", "直行设置", "执行设置", "只行设置", "之行设置", "执型设置", "到路口后直行")) {
            assertTrue(CommandRouting.planDictationContent(text) is CommandRouting.DictationContentDecision.InsertText)
            assertEquals(text, dictation.correct(DictationTerms.preserveWordSpacing(text)))
        }
    }

    @Test fun automaticStartPersistsAndOnlyChoosesTheInitialApplication() {
        val blank = VoiceShortcut("", "", "", autoStart = true)
        val remembered = blank.rememberStart(app)
        assertEquals(remembered, VoiceShortcut.decode(remembered.encode(), draft = true))
        assertTrue(remembered.needsInitialLaunch("launcher"))
        assertFalse(remembered.needsInitialLaunch("settings"))
        assertEquals(remembered, remembered.rememberStart(ShortcutStep.OpenApp("chat/.Home","聊天")))
        assertEquals("", blank.copy(steps = listOf(tap)).rememberStart(app).component)
        assertFalse(remembered.copy(steps = listOf(app, tap)).needsInitialLaunch("launcher"))
    }

    @Test fun manualCurrentAndExistingScriptsKeepTheirStartingChoice() {
        val s = VoiceShortcut("设置", app.label, app.component, listOf(tap), true)
        val manual = s.withStart("", "")
        assertFalse(manual.autoStart)
        assertEquals(manual, manual.rememberStart(app))
        val old = JSONObject(manual.encode()).apply { remove("autoStart") }.toString()
        assertEquals(manual, VoiceShortcut.decode(old))
        assertFalse(manual.needsInitialLaunch("launcher"))
        val explicit = s.withStart("设置", app.component)
        assertTrue(explicit.needsInitialLaunch("settings"))
    }

    @Test fun actualLauncherOrRecorderToApplicationTransitionIsOneOpen() {
        for (source in listOf("home", "self")) {
            val nav = ShortcutNavigation()
            nav.enter(source, null, true, false, 12)
            assertTrue(nav.enter("settings", settings, false, true, 14).opened)
            assertFalse(nav.enter("settings", settings, false, true, 17).opened)
            assertTrue(nav.enter("gallery", null, false, true, 20).opened)
            assertFalse(nav.enter("gallery", null, false, true, 21).opened)
            assertTrue(nav.enter("settings", settings, false, true, 22).opened)
            assertFalse(nav.enter("system", null, false, false, 23).opened)
            nav.enter(source, null, true, false, 110)
            nav.launched("settings", 125)
            assertFalse(nav.enter("settings", settings, false, true, 140).opened)
            nav.enter(source, null, true, false, 400)
            assertTrue(nav.enter("settings", settings, false, true, 420).opened)
        }
    }

    @Test fun foregroundResultsIncludeManualHomeAndRepeatedLaunchesOnce() {
        val nav = ShortcutNavigation()
        val path = listOf("home", "settings", "settings", "home", "home", "gallery", "home", "settings")
        val recorded = path.mapIndexedNotNull { i, pkg ->
            val home = pkg == "home"
            val result = nav.enter(pkg, null, home, !home, i.toLong(), isHome = home)
            when { result.home -> "HOME"; result.opened -> pkg; else -> null }
        }
        assertEquals(listOf("settings", "HOME", "gallery", "HOME", "settings"), recorded)
        nav.launched("home", 20)
        assertFalse(nav.enter("home", null, true, false, 22, isHome = true).home)
        nav.enter("gallery", null, false, true, 23)
        nav.acted("gallery", 24, back = true)
        assertFalse(nav.enter("home", null, true, false, 26, isHome = true).home)
    }

    @Test fun replaceOnlyCurrentLauncherStepsWithPortableLaunch() {
        val home = target.copy(page = target.page.copy(owner = "home"))
        val shortcut = VoiceShortcut("", "", "", listOf(tap, ShortcutStep.Swipe("swipe_left","home"),
            ShortcutStep.Captured(RecordedAction(RecordedKind.TAP,home))), true)
        assertEquals(listOf(tap), shortcut.beforeOpen("home",0).steps)
        assertEquals(shortcut.steps.take(2), shortcut.beforeOpen("home",2).steps)
        assertEquals(shortcut, shortcut.beforeOpen("different",0))
    }

    @Test fun settingsWifiEdgeBackBluetoothInRecordedOrder() {
        val nav = ShortcutNavigation()
        fun enter(page: RecorderPage, at: Long) = nav.enter("settings", page, false, true, at).back
        assertFalse(enter(settings, 100)); nav.acted("settings", 200)
        assertFalse(enter(wifi, 230))
        assertTrue(enter(settings, 490))
        assertFalse(enter(settings, 510)); nav.acted("settings", 540)
        assertFalse(enter(bluetooth, 560))
        assertTrue(enter(settings, 710))
    }

    @Test fun observedClickScrollOrExplicitVoiceBackDoesNotCreateASecondBack() {
        for (sameActivity in listOf(true,false)) {
            val a = if (sameActivity) wifi else settings
            val b = bluetooth
            val nav = ShortcutNavigation()
            nav.enter("settings",a,false,true,10)
            nav.enter("settings",b,false,true,50)
            nav.acted("settings",100)
            assertFalse(nav.enter("settings",a,false,true,123).back)
            assertFalse(nav.enter("other",a,false,true,160).back)
            nav.reset()
            assertFalse(nav.enter("settings",a,false,true,230).back)
        }
    }

    @Test fun distinctWindowsAndRecoveredActivityCanIdentifyReturn() {
        val nav = ShortcutNavigation()
        val a = RecorderPage("same.Main",2,"")
        val b = a.copy(window = 3)
        nav.enter("app",a,false,true,10)
        nav.enter("app",b,false,true,30)
        assertTrue(nav.enter("app",a,false,true,50).back)
        nav.enter("app",b.copy(activity="other.Sub"),false,true,80)
        assertTrue(nav.enter("app",a.copy(window=5),false,true,100).back)
    }

    @Test fun delayedClickAndWindowRollbackOnlyContributeOneStepInEitherOrder() {
        val step = ShortcutStep.System(ShortcutStep.SystemAction.BACK, "settings")
        val returns = InferredReturn()
        returns.schedule(1100, step)
        assertTrue(returns.acceptClick(1080, "settings"))
        assertNull(returns.flush())
        returns.schedule(2100, step)
        assertEquals(step, returns.flush())
        assertFalse(returns.acceptClick(2070, "settings"))
        assertTrue(returns.acceptClick(2300, "settings"))
    }

    @Test fun twoActualBacksAndDifferentPackagesAreNotCollapsed() {
        val step = ShortcutStep.System(ShortcutStep.SystemAction.BACK, "settings")
        val returns = InferredReturn()
        returns.schedule(1000, step)
        assertTrue(returns.acceptClick(1130, "settings"))
        assertEquals(step, returns.flush())
        assertTrue(returns.acceptClick(1000, "chat"))
        returns.reset()
        assertTrue(returns.acceptClick(1000, "settings"))
    }

    @Test fun aVoiceBackWithASlowPageTransitionIsNotInferredTwice() {
        val nav = ShortcutNavigation()
        nav.enter("settings", settings, false, true, 100)
        nav.enter("settings", wifi, false, true, 200)
        nav.acted("settings", 240, back = true)
        assertFalse(nav.enter("settings", settings, false, true, 1740).back)
    }

    @Test fun globalBackRecognisesNavigationButtonButNotUnrelatedSystemUiClicks() {
        assertTrue(RecordedBack.system("com.android.systemui","com.android.systemui:id/back",null))
        assertTrue(RecordedBack.system("com.android.systemui",null,"返回"))
        assertFalse(RecordedBack.system("other","other:id/back","向上导航"))
        assertFalse(RecordedBack.system("com.android.systemui","com.android.systemui:id/home","返回桌面"))
        assertTrue(RecordedBack.described("Navigate up")); assertTrue(RecordedBack.described("向上导航"))
        assertFalse(RecordedBack.described("返回付款"))
        val step = ShortcutStep.Captured(RecordedAction(RecordedKind.TAP,target.copy(text = "", desc = "向上导航")))
        val saved = VoiceShortcut("测试","","",listOf(step, ShortcutStep.System(ShortcutStep.SystemAction.BACK,"settings")))
        assertEquals(saved, VoiceShortcut.decode(saved.encode()))
    }

    @Test fun precisionKeepsRecordingAndHonoursControlsInFlight() {
        repeat(5) { assertEquals(RecorderControl.PRECISION, precisionAfterStroke(true,null,it)) }
        for (control in listOf(RecorderControl.CANCEL,RecorderControl.PAUSE,RecorderControl.FINISH))
            assertEquals(control, precisionAfterStroke(true,control,2))
        assertEquals(RecorderControl.CANCEL, precisionAfterStroke(false,null,1))
        assertEquals(RecorderControl.CANCEL, precisionAfterStroke(true,null,VoiceShortcut.LIMIT))
        for (word in listOf("常规录制","退出精准手势"))
            assertTrue(RecorderControl.consume(word,true) { assertEquals(RecorderControl.CANCEL,it) })
    }

    @Test fun rawCoordinatesAndBatchedPointsKeepActualScreenDistance() {
        val rawX = TracePoint.historyRaw(60f, 140f, 100f)
        val rawY = TracePoint.historyRaw(83f, 193f, 120f)
        val first = TracePoint.fromScreen(rawX,rawY,1080,2400,0)
        val last = TracePoint.fromScreen(140f,193f,1080,2400,90)
        assertEquals(100.0,first.x*1079,.001)
        assertEquals(156.0,first.y*2399,.001)
        assertEquals(40.0,(last.x-first.x)*1079,.001)
        assertEquals(37.0,(last.y-first.y)*2399,.001)
    }

    @Test fun sliderTravelDoesNotStretchWhenTheControlIsRedrawnOrResized() {
        val points = listOf(TracePoint(.2,.22,0),TracePoint(.28,.22,60),TracePoint(.3,.22,100))
        val gesture = RecordedAction(RecordedKind.GESTURE,target,points,endpoint = target.copy(id="id/thumb"))
        val mapped = gesture.retargetPath(FractionBox(.2,.2,.95,.4), FractionBox(.65,.2,.95,.4))!!
        for (i in points.indices) {
            assertEquals(points[i].x - points[0].x, mapped[i].x - mapped[0].x, 1e-8)
            assertEquals(points[i].y - points[0].y, mapped[i].y - mapped[0].y, 1e-8)
            assertEquals(points[i].ms, mapped[i].ms)
        }
        assertTrue(RecordedAction.read(gesture.json()).target.range)
        assertFalse(StepTarget.read(target.json().apply { remove("range") }).range)
    }

    @Test fun rangeValueMayChangeWithoutConfusingTwoDistinctVolumeSliders() {
        val value = target.copy(desc = "媒体音量 30%")
        assertTrue(value.labelsAgree(value.copy(desc = "媒体音量 65%")))
        assertFalse(value.labelsAgree(value.copy(desc = "铃声音量 65%")))
        assertFalse(value.copy(range = false).labelsAgree(value.copy(desc = "媒体音量 65%")))
    }

    @Test fun slowingASliderAffectsOnlyTimeAndKeepsItInOneStroke() {
        val span = listOf(TracePoint(.1,.3,0),TracePoint(.5,.3,30),TracePoint(.505,.3,120))
        val bounded = GestureTiming.duration(span,1000,2000,1f,true)
        assertTrue(bounded in 121..240)
        assertTrue(GestureTiming.duration(span,1000,2000,1f,false) > 120)
        val flick = listOf(span[0], TracePoint(.2,.3,60), TracePoint(.5,.3,120))
        assertEquals(120L,GestureTiming.duration(flick,1000,2000,1f,false))
        assertEquals(listOf(span),GestureTiming.strokes(span,1000,2000,0f))
        val hold = listOf(span[0],span[0].copy(ms=540))
        assertEquals(540L,GestureTiming.duration(hold,1000,2000,1f,true))
    }
}

package com.voicecontrol.app

import com.voicecontrol.app.LabNavigationGuide.Step
import com.voicecontrol.app.LabNavigator.Screen
import com.voicecontrol.app.LabNavigator.Target
import org.junit.Assert.*
import org.junit.Test

class LabNavigationGuideTest {
    private val back = Target(-1,"返回",70,130)
    private val chat = Screen("chat","com.tencent.mm",emptyList(),back = back,editorOpen = true)
    private val tabs = listOf(Target(1,"通讯录"),Target(2,"发现"),Target(3,"我"))
    private val home = Screen("home","com.tencent.mm",tabs)
    private val discover = Screen("discover","com.tencent.mm",tabs + Target(4,"朋友圈"),title="发现")

    @Test fun returnFromChatThenUseTheCurrentTabsAndVisibleRow() {
        for (phrase in listOf("帮我打开微信朋友圈","打开微信看朋友圈","打开微信的朋友圈","去微信里面找朋友圈")) {
            val goal = LabNavigatorRules.unambiguousGoal(phrase)
            assertEquals(phrase,"朋友圈",goal)
            val app = requireNotNull(LabNavigatorRules.requestedName(phrase))
            assertTrue(phrase,LabNavigatorRules.matchesApp(app,"微信",false))
            assertFalse(phrase,LabNavigatorRules.onlyOpen(app,"微信",false))
            val guide = LabNavigationGuide(goal)
            assertEquals(Step.Back,guide.next(chat))
            guide.moved(Step.Back)
            assertFalse(guide.canSave)
            assertEquals(Step.Unclear,guide.next(chat))
            val next = guide.next(home)
            assertEquals(Step.Open(tabs[1]),next)
            guide.moved(next)
            assertEquals(Step.Unclear,guide.next(home))
            assertEquals(Step.Unclear,guide.next(discover))
            assertEquals("朋友圈",LabListSearch.visible(discover,goal)?.label)
            assertNull(LabListSearch.visible(chat,goal))
        }
        assertFalse(LabNavigatorRules.matchesApp("微信看图工具","微信",false))
    }

    @Test fun noPhantomBackOrTabFromOtherPages() {
        val guide = LabNavigationGuide("朋友圈")
        for (page in listOf(chat.copy(back=null),chat.copy(packageName="org.another"),home.copy(targets=listOf(tabs[1])),
            home.copy(targets=tabs + Target(5,"发现")),home.copy(unavailable=listOf("发现")),
            home.copy(packageName="org.another"),home.copy(title="发现"))) {
            assertEquals(Step.Unclear,guide.next(page))
        }
        assertEquals(Step.Unclear,LabNavigationGuide(null).next(chat))
        assertEquals(Step.Unclear,LabNavigationGuide("历史记录").next(chat))
        assertEquals(Step.Open(tabs.last()),LabNavigationGuide("收藏").next(home))
    }

    @Test fun draftIsNeverLeftOnAnImplicitOrOutdatedAnswer() {
        val current = chat.copy(hasDraft=true)
        val guide = LabNavigationGuide("朋友圈")
        val ask = guide.next(current) as Step.Ask
        guide.moved(ask)
        assertTrue(ask.prompt.text.contains("返回上页"))
        for (reply in listOf("嗯","可以","不返回","返回上页再发送","取消","返回到桌面","朋友圈","发现")) {
            assertNull(reply,ask.prompt.answer(reply,current))
        }
        assertNull(ask.prompt.answer("返回上页",current.copy(fingerprint="edited")))
        assertNull(ask.prompt.answer("返回上页",current.copy(hasDraft=false)))
        assertEquals(Step.Back,ask.prompt.answer("返回上页。",current))
        assertEquals(Step.Unclear,guide.clarify(current))
    }

    @Test fun questionsOnlyReferToUniqueVisibleOptionsAndExpireOnChange() {
        val page = home.copy(packageName="org.example",targets=listOf(Target(1,"首页"),Target(2,"我的"),Target(3,"更多")))
        val guide = LabNavigationGuide("历史记录")
        val ask = guide.clarify(page,listOf(2,3)) as Step.Ask
        assertEquals(listOf("我的","更多"),ask.prompt.choices.map { it.label })
        for (text in listOf("我的","选我的","先点我的","点击我的","去我的")) {
            assertEquals(Step.Open(page.targets[1]),ask.prompt.answer(text,page))
        }
        for (text in listOf("击我的","首页","第二个","点我的收藏","返回","返回上页","取消","别点我的")) {
            assertNull(ask.prompt.answer(text,page))
        }
        assertNull(ask.prompt.answer("更多",page.copy(fingerprint="other")))
        assertEquals(Step.Unclear,guide.clarify(page,listOf(2,5)))
        assertEquals(Step.Unclear,guide.clarify(page,listOf(2,2)))
        assertEquals(Step.Unclear,guide.clarify(page.copy(unavailable=listOf("更多")),listOf(2,3)))
        guide.moved(ask)
        assertEquals(Step.Unclear,guide.clarify(page))
    }

    @Test fun suggestionCannotIncludeAnActionOrInventedWords() {
        val valid = requireNotNull(LabPolicy.parse("""{"ask":[2,3]}"""))
        assertEquals(listOf(2,3),valid.ask)
        assertNull(home.uniqueTarget(valid.id))
        for (invalid in listOf("""{"ask":[2]}""","""{"ask":[3,3]}""","""{"ask":[-1,2]}""",
            """{"ask":[2,"我的"]}""","""{"ask":[2,3],"id":3}""","""{"ask":[1,2,3]}""")) {
            assertNull(invalid,LabPolicy.parse(invalid))
        }
    }

    @Test fun countsAreIgnoredOnlyOnTabsAndKnownSuffixes() {
        assertEquals("发现",LabNavigatorRules.label("发现，选项卡，3条未读消息"))
        assertNull(LabNavigatorRules.label("发现，点此关注"))
        val bottom = LabNavigatorRules.Button(allowBadge=true)
        bottom.add("发现")
        bottom.add("9")
        assertFalse(bottom.blocked)
        assertEquals("发现",bottom.name)
        bottom.add("陌生人")
        assertTrue(bottom.blocked)
        val plain = LabNavigatorRules.Button()
        plain.add("发现")
        plain.add("9")
        assertTrue(plain.blocked)
    }
}

package com.voicecontrol.app

import com.voicecontrol.app.LabConversation.Mode
import org.junit.Assert.*
import org.junit.Test

class LabConversationTest {
    private val chat = LabConversation()

    @Test fun fontRequestsStayInNavigationEvenWithPoliteSpeechOrAnAlternativeMenuName() {
        for (text in listOf("帮我找到调字号的地方","找字体","你帮我找一下调字体大小的地方",
            "替我找到字体样式和大小","我想找一下字号","帮我找到字体样式与大小")) {
            assertEquals(text, Mode.NAVIGATE,chat.mode(text))
            assertTrue(text,LabPolicy.equivalent(LabNavigatorRules.unambiguousGoal(text),"字号"))
            assertEquals(text,"打开系统设置，找到字体大小",LabNavigatorRules.launchGoal(text))
        }
        for (text in listOf("先别找字体","帮我看看字体和亮度哪个好","字号怎么调","我找不到字体怎么办",
            "我刚才找字体","字体还是收藏","不想调字号","请问能帮我找到调字号的地方吗"))
            assertNotEquals(text,Mode.NAVIGATE,chat.mode(text))
        assertEquals("在微信里找字号",LabNavigatorRules.launchGoal("在微信里找字号"))
    }

    @Test fun conversationIsNotPermissionToSeeOrAct() {
        for (line in listOf("你好","你在干嘛","给我讲个笑话","再短一点","说说微信朋友圈怎么打开","你为什么没有打开微信",
            "我刚才说了什么","我喜欢海边","为什么天是蓝的","我这里的天气怎么样","我现在在哪里",
            "这里有点冷怎么办","看屏幕功能是什么意思","你能看到我的屏幕吗","我这里是南方","屏幕亮度怎么调",
            "不要看屏幕","不要打开微信","点击这个按钮以后卡住了","打开微信以后没反应","点开相册之后会怎样",
            "如果我说打开相册","帮我解释打开微信这句话","这里的天气怎么这么热","我说的是这个按钮",
            "怎么打开微信朋友圈","能不能告诉我微信怎么用","我们聊过这个游戏吗")) {
            assertEquals(line,Mode.CHAT,chat.mode(line))
            assertFalse(line,chat.canRead(line))
        }
    }

    @Test fun screenQuestionNeedsNoPrefixAndCannotTouchAnything() {
        for (line in listOf("这是什么页面","这个游戏怎么玩","我该点哪个","当前屏幕上有什么","你看到了什么",
            "这个按钮怎么点","这一步该怎么做","为什么这里是灰色的","这两个选项有什么区别","右上角是什么",
            "这个图标有什么用","帮我看看这是什么","这个提示是什么意思","解释一下这个提示","这是什么页面然后点击开始")) {
            assertEquals(line,Mode.READ,chat.mode(line))
        }
    }

    @Test fun namedNavigationAndVisualActionsAreDistinct() {
        for (line in listOf("帮我打开微信朋友圈","打开微信","打开设置","打开系统设置，找到字体大小","微信朋友圈"))
            assertEquals(line,Mode.NAVIGATE,chat.mode(line))
        for (line in listOf("帮我点那个蓝色按钮","请帮我走一步棋","把蓝色方块拖到空位","帮我往上滑一下","指出蓝色方块"))
            assertEquals(line,Mode.VISUAL,chat.mode(line))
        for (line in listOf("打开微信？","把蓝色方块拖到空位吗","不要帮我点这个按钮","请别打开设置","我想知道如何打开设置"))
            assertFalse(line,chat.mode(line) in setOf(Mode.NAVIGATE,Mode.VISUAL))
    }

    @Test fun conversationalTapsUseTheCurrentViewOnce() {
        for (line in listOf("帮我点开旁边绿色的洗发水", "你帮我点开旁边那个绿色的洗发水",
            "帮我点旁边的绿色洗发水", "帮我打开那个绿色瓶子的洗发水", "点开右下角绿色的那款",
            "你，帮我点开，旁边那个绿色的。", "麻烦你，给我点一下左侧的图标", "点击旁边那张照片",
            "打开中间的滑板", "帮我点开这张拼图", "请你帮我打开那个蓝色的拖把",
            "帮我点右边的商城入口", "点开右侧的相册", "打开旁边的消息列表", "点开 5090 显卡")) {
            assertFalse(line, LabConversation.localCommand(line))
            assertEquals(line, Mode.VISUAL, chat.mode(line))
            val task = requireNotNull(LabVisual.task(line)) { line }
            assertEquals(line, setOf(LabVisual.Action.TAP), task.actions)
            assertEquals(line, 1, task.limit)
            assertFalse(line, task.pointOnly || task.realtime)
        }
    }

    @Test fun visualDescriptionsNeedAnActualRequest() {
        for (line in listOf("你能帮我点开旁边那个绿色的吗", "教我怎么打开右下角那张图",
            "帮我打开旁边那款？", "不要，帮我点旁边的那个", "点开右边那个以后卡住了",
            "我想知道怎么点开绿色的那款", "帮我点开右边的图标是什么意思", "刚才点开了旁边那个",
            "停止操作", "你知道怎么打开相册吗", "绿色的瓶子很好看")) {
            assertFalse(line, chat.mode(line) in setOf(Mode.NAVIGATE, Mode.VISUAL))
            assertFalse(line, LabConversation.localCommand(line))
        }
        for (line in listOf("打开微信", "打开微信朋友圈", "帮我打开系统设置", "打开相册"))
            assertEquals(line, Mode.NAVIGATE, chat.mode(line))
        for (line in listOf("点击二", "点击5090", "点击评论", "点击第一个", "长按二", "输入"))
            assertTrue(line, LabConversation.localCommand(line))
        assertFalse(chat.acceptsNavigation("帮我打开旁边的图标", "打开旁边的图标"))
    }

    @Test fun pictureQuestionsCanDescribeModelNumbersButNotCredentials() {
        for (line in listOf("你看到了什么", "这屏幕上有什么", "这个页面上有什么"))
            assertEquals(line, Mode.READ, chat.mode(line))
        val answer = "有一张 RTX 5090 显卡。"
        assertEquals(LabDialogue.Reply.Say(answer), LabDialogue.parse("""{"say":"$answer"}""", true))
        assertNull(LabDialogue.parse("""{"say":"验证码是5090"}""", true))
        assertNull(LabDialogue.parse("""{"say":"密钥是5090"}""", true))
        assertNull(LabDialogue.parse("""{"say":"密码是5090"}""", true))
    }

    @Test fun modelCannotMakeAnUnrelatedDestinationOrConfuseSimilarNames() {
        assertFalse(chat.acceptsNavigation("你好","打开设置"))
        assertFalse(chat.acceptsNavigation("如何打开微信","打开微信"))
        assertFalse(chat.acceptsNavigation("打开微信输入法","打开微信"))
        assertFalse(chat.acceptsNavigation("那就打开它","打开设置"))
        chat.remember("怎么打开微信朋友圈","打开微信，在发现里找朋友圈")
        assertEquals(Mode.CHAT,chat.mode("那就打开它"))
        assertTrue(chat.acceptsNavigation("那就打开它","打开微信朋友圈"))
        assertFalse(chat.acceptsNavigation("那就打开它","打开微信"))
        assertFalse(chat.acceptsNavigation("那就打开它","打开系统设置"))
        assertFalse(chat.acceptsNavigation("说说看","打开微信朋友圈"))
        for (previous in listOf("微信是做什么的","微信是干什么的","我该怎么打开微信","微信有什么用","微信是什么软件")) {
            chat.remember(previous,"可以和朋友聊天")
            assertTrue(previous,chat.acceptsNavigation("那就打开它","打开微信"))
        }
        for (previous in listOf("微信和相册","微信输入法好用吗","不是微信，是相册","不要打开微信","你是谁")) {
            chat.remember(previous,"微信")
            assertFalse(previous,chat.acceptsNavigation("那就打开它","打开微信"))
        }
    }

    @Test fun recentTurnsStayIndependentAndReferencesExpireOnPageChangeAndExit() {
        for (i in 1..5) chat.remember("问题$i","回答$i")
        val old = chat.history()
        assertEquals(listOf("问题3","问题4","问题5"), old.map { it.user })
        assertFalse(chat.canRead("那右边呢"))
        chat.remember("这是哪个游戏","拼图",true)
        assertEquals(Mode.READ,chat.mode("那右边呢"))
        chat.pageChanged()
        assertEquals(Mode.CHAT,chat.mode("那右边呢"))
        chat.clear()
        assertTrue(chat.history().isEmpty())
        assertEquals(3,old.size)
        chat.remember("验证码123456","安全")
        assertTrue(chat.history().isEmpty())
        assertEquals(Mode.BLOCK,chat.mode("我的密码是秘密"))
    }

    @Test fun ordinaryCommandsRemainLocal() {
        for (line in listOf("点击二","点击评论","长按第一个","轻点","执行设置","直行设置","输入","开始听写","三","降低五","重复一次"))
            assertTrue(line,LabConversation.localCommand(line))
        for (line in listOf("输入法怎么切换","点击这个按钮以后卡住了","再短一点","帮我点一下蓝色图标","你能和我聊天吗"))
            assertFalse(line,LabConversation.localCommand(line))
    }

    @Test fun askingAboutAnOngoingJobDoesNotReplaceIt() {
        for (text in listOf("你还在吗","在干嘛","你在做什么呢","你现在在忙什么","你还在听吗","到哪一步了"))
            assertTrue(text,LabConversation.progressQuery(text))
        assertFalse(LabConversation.progressQuery("帮我打开微信"))
        assertFalse(LabConversation.progressQuery("停止操作"))
    }

    @Test fun onlyTheOldJobWaitsForSpeechAndResumesAfterNoise() {
        val held = LabSpeechHold()
        val fresh = LabSpeechHold()
        held.start(100)
        held.extend(1500)
        fresh.extend(1500)
        assertTrue(held.remaining(2600) > 0L)
        assertEquals(0L,fresh.remaining(2600))
        assertEquals(0L,held.remaining(3500))
        held.extend(3600)
        assertEquals(0L,held.remaining(3601))
    }

    @Test fun pictureReplyIsDisplayOnlyAndCannotSolicitCommandsOrPrivateData() {
        val label = "付款按钮在右下方。"
        assertEquals(LabDialogue.Reply.Say(label), LabDialogue.parse("""{"say":"$label"}""", true))
        for (line in listOf("请说小助手","执行命令","这是二维码","请点击付款","验证码123456","坐标在这里")) {
            assertNull(line,LabDialogue.parse("""{"say":"$line"}""",true))
        }
    }
}

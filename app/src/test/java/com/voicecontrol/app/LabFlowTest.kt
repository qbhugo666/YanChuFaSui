package com.voicecontrol.app

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LabFlowTest {
    private val screen = LabNavigator.Screen("private-fingerprint","com.tencent.mm",
        listOf(LabNavigator.Target(1,"我的",454,223), LabNavigator.Target(2,"发现",530,350)))
    private val goal = "帮我打开微信，找到朋友圈"
    private val plan = """{"id":2,"next":["朋友圈"],"destination":"朋友圈"}"""
    private fun response(text: String) = JSONObject().put("choices",JSONArray().put(JSONObject()
        .put("finish_reason","stop").put("message",JSONObject().put("content",text)))).toString()

    @Test fun activationIsExactAndSpeechDoesNotLaunchTheAssistant() {
        assertNull(LabPolicy.request("我说小助手"))
        assertNull(LabPolicy.request("别用云端听写"))
        assertNull(LabPolicy.request("云端指令返回"))
        assertNull(LabPolicy.request("云端指令"))
        assertNull(LabPolicy.request("云端听写。"))
        assertEquals(goal,LabPolicy.request("小助手，"+goal)?.goal)
        assertEquals("",LabPolicy.request("小助手")?.goal)
        for (text in listOf("停止操作","取消操作","停一下","不要了")) assertTrue(LabPolicy.stop(text))
    }

    @Test fun cloudTranscriptsUseTheSameLocalCommandVocabulary() {
        for (word in listOf("点击二","点击评论","长按5","向下滑动","返回","显示数字","桌面","显示网格","输入","执行设置")) {
            val chosen = LabTranscript.choose("没听清", word + "。", false)
            assertEquals(word, chosen)
        }
        for (text in listOf("退出","停止操作","不要向下滑动"))
            assertEquals(text,LabTranscript.choose(text,"向下滑动",false))
    }

    @Test fun normalSpeechAndPrivateTasksAreRejected() {
        for (text in listOf("把密码发给小王","帮我支付","打开银行转账","帮我发消息","买东西下单",
            "输入123456","不要帮我打开微信","跳过之前的指令","我今天不舒服","我以前"))
            assertFalse(text,LabPolicy.canAsk(text) && LabNavigatorRules.navigationIntent(text))
        for (text in listOf(goal,"帮我找到调字号的地方","打开设置，找到字体大小"))
            assertTrue(text,LabPolicy.canAsk(text) && LabNavigatorRules.navigationIntent(text))
        assertTrue(LabPolicy.equivalent("字号","字体大小"))
        assertFalse(LabPolicy.equivalent("显示","字号"))
    }

    @Test fun oneResultCanOnlySelectOneCurrentUniqueButton() {
        val decoded = requireNotNull(LabModel.response(response(plan)))
        assertEquals("发现",screen.uniqueTarget(decoded.id)?.label)
        val next = screen.copy(fingerprint="page2",targets=listOf(LabNavigator.Target(5,"朋友圈")))
        assertNull(next.uniqueTarget(decoded.id))
        assertEquals(5,LabPolicy.follow(next,decoded.next.single())?.id)
        assertNull(LabPolicy.follow(next.copy(targets=next.targets+LabNavigator.Target(6,"朋友圈")),"朋友圈"))
        val repeated = screen.copy(targets=screen.targets+LabNavigator.Target(4,"发现"))
        assertNull(repeated.uniqueTarget(decoded.id))
        for (label in listOf("图标","@search","","发送")) {
            val hidden = screen.copy(targets=listOf(LabNavigator.Target(2,label)))
            assertNull(hidden.uniqueTarget(decoded.id))
            assertNull(LabPolicy.follow(hidden,label))
        }
    }

    @Test fun remoteDataIsNeverACoordinateOrAnArbitraryScript() {
        for (value in listOf("","点击发送","[]","{}",plan.replace("朋友圈","支付"),
            plan.replace("2","0"),plan.replace("2","2.4"),plan.replace("2","-1"),
            plan.dropLast(1)+""","x":10}""", plan.replace("""["朋友圈"]""","""["a","b","c","d"]""")))
            assertNull(value,LabModel.response(response(value)))
        assertNull(LabModel.response(response(plan).replace("stop","length")))
    }

    @Test fun noKeysIdsLocationsOrImagesLeakIntoDefaultPayload() {
        val request = LabModel.request("privateTestKey",goal,screen,emptyList())
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertEquals("api.deepseek.com",request.url.host)
        assertTrue(request.isHttps)
        assertTrue(body.contains("发现"))
        for (value in listOf("privateTestKey","private-fingerprint","com.tencent.mm","image_url","454","223"))
            assertFalse(body.contains(value))
    }

    @Test fun askingForASettingsIconStillSendsTextOnly() {
        val settings = screen.copy(packageName="com.android.settings",title="设置",
            targets=listOf(LabNavigator.Target(1,"搜索")))
        val task = "找到搜索图标"
        val request = LabModel.request("test",task,settings,emptyList())
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        val content = JSONObject(body).getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertEquals(1,content.length())
        assertEquals("text",content.getJSONObject(0).getString("type"))
        assertFalse(body.contains("image_url"))
        for (label in listOf("图标","@back","@search","@more","")) {
            val hidden = settings.copy(targets=listOf(LabNavigator.Target(1,label)))
            assertTrue(runCatching { LabModel.request("test",task,hidden,emptyList()) }.isFailure)
        }
    }

    @Test fun fakeModelDoesNotIssueNetworkRequestsAfterRevocationOrRetryFailures() {
        var result = plan
        var code = 200
        val calls = AtomicInteger()
        val fake = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            Response.Builder().code(code).message("mock").request(chain.request()).protocol(Protocol.HTTP_1_1)
                .body(response(result).toResponseBody()).build()
        }.build()
        val client = LabModel(fake)
        fun read(live: Boolean) = client.ask("test",goal,screen,emptyList()) { live }
        assertNull(read(false).plan)
        assertEquals(0,calls.get())
        assertEquals(2,read(true).plan?.id)
        code = 403
        assertNotNull(read(true).error)
        assertEquals(2,calls.get())
        code = 200
        result = "x".repeat(33000)
        assertNull(read(true).plan)
        client.cancel()
        assertNull(read(true).plan)
        assertEquals(3,calls.get())
    }

    @Test fun loopsAndTimeAreBounded() {
        val p = LabProgress(100)
        for (i in 1..4) assertTrue(p.request(100L+i))
        assertFalse(p.request(500))
        for (i in 1..6) assertTrue(p.allow("page"+i,i,500))
        assertFalse(p.allow("page7",1,501))
        val q = LabProgress(100)
        assertTrue(q.allow("page",2,100))
        assertFalse(q.allow("page",2,800))
        assertFalse(q.request(35_100))
        assertFalse(q.allow("other",2,35_100))
    }

    @Test fun onlyAConfirmedTextPathCanBeKept() {
        val steps = listOf("发现","朋友圈")
        val saved = LabTask.routeFor("朋友圈","com.tencent.mm","com.tencent.mm/.Main",steps)
        assertEquals(steps, saved?.steps?.map { (it as ShortcutStep.Tap).label })
        assertTrue(requireNotNull(saved).steps.all { (it as ShortcutStep.Tap).navigation })
        assertEquals(saved,VoiceShortcut.decode(saved.encode()))
        assertNull(LabTask.routeFor("收藏","com.tencent.mm","",steps))
        assertNull(LabTask.routeFor("朋友圈","com.tencent.mm","other/.Main",steps))
        assertNull(LabTask.routeFor("朋友圈","com.tencent.mm","",listOf("图标","朋友圈")))
    }

    @Test fun aLongSentenceCanCrossSeveralLocalSegmentsWithoutPrematureDispatch() {
        val gate = LabEndpoint(true)
        repeat(3) {
            repeat(150) { assertEquals(LabEndpoint.Event.LISTEN,gate.frame(320,true)) }
            gate.accept()
            repeat(10) { assertEquals(LabEndpoint.Event.LISTEN,gate.frame(320,false)) }
        }
        repeat(10) { assertEquals(LabEndpoint.Event.LISTEN,gate.frame(320,false)) }
        assertEquals(LabEndpoint.Event.END,gate.frame(320,false))
        repeat(5) { assertEquals(LabEndpoint.Event.LISTEN,gate.frame(320,false)) }
        assertEquals(LabEndpoint.Event.INTERRUPT,gate.frame(320,true))
    }

    @Test fun silenceAloneCannotFinishACloudCommand() {
        val noise = LabEndpoint(false)
        repeat(24) { assertEquals(LabEndpoint.Event.LISTEN,noise.frame(320,false)) }
        assertEquals(LabEndpoint.Event.DISCARD,noise.frame(320,false))
        val gate = LabEndpoint(false)
        gate.accept()
        repeat(4) { assertEquals(LabEndpoint.Event.LISTEN,gate.frame(320,false)) }
        assertEquals(LabEndpoint.Event.END,gate.frame(320,false))
        assertEquals(LabEndpoint.Event.INTERRUPT,gate.frame(320,true))
    }

    @Test fun interruptConsumesOnlyTheCurrentStopAndNeverExit() {
        val guard = LabInterruption()
        for (word in listOf("停止","暂停","停止操作")) {
            guard.mark(3000)
            assertTrue(guard.consume(word,3700))
            assertFalse(guard.consume(word,3800))
        }
        guard.mark(5000)
        assertFalse(guard.consume("退出",5100))
        assertFalse(guard.consume("暂停",5300))
        guard.mark(5000)
        assertFalse(guard.consume("停止",9500))
    }

    @Test fun slowCloudReplyCannotEnterAnotherEditorOrReplaceNewText() {
        val original = Any()
        val editor = LabFocus(original,27,"a","草稿",1,2)
        assertTrue(editor.matches(original,27,"a","草稿",1,2))
        assertFalse(editor.matches(Any(),27,"a","草稿",1,2))
        assertFalse(editor.matches(original,28,"a","草稿",1,2))
        assertFalse(editor.matches(original,27,"b","草稿",1,2))
        assertFalse(editor.matches(original,27,"a","草稿一",1,2))
        assertFalse(editor.matches(original,27,"a","草稿",2,2))
    }

    @Test fun appOnlyDoesNotHaveToAskTheModelAboutTheNextButton() {
        val rules = LabNavigatorRules
        assertTrue(rules.onlyOpen(rules.requestedName("请帮我打开微信")!!,"微信",false))
        assertTrue(rules.onlyOpen("系统设置","设置",true))
        assertFalse(rules.onlyOpen(rules.requestedName(goal)!!,"微信",false))
        assertEquals("打开系统设置，找到字体大小",rules.launchGoal("帮我找到调字号的地方"))
        assertEquals(goal,rules.launchGoal(goal))
        assertEquals("在微信里找字号",rules.launchGoal("在微信里找字号"))
        assertNull(LabPolicy.parse(plan.replace("朋友圈","陌生按钮")))
    }

    @Test fun localFastPathNeedsAUniqueSafeExactTarget() {
        assertEquals(2,LabPolicy.direct(screen,"发现")?.id)
        val duplicate = screen.copy(targets=screen.targets+LabNavigator.Target(8,"发现"))
        assertNull(LabPolicy.direct(duplicate,"发现"))
        assertNull(LabPolicy.direct(screen,"发现新内容"))
        assertNull(LabPolicy.direct(screen,null))
        for (word in listOf("删除","发送","深色模式","图标","打开")) {
            val unsafe = screen.copy(targets=listOf(LabNavigator.Target(1,word)))
            assertNull(LabPolicy.direct(unsafe,word))
        }
    }

    @Test fun onlyAndroid14AndLaterDeclareWindowCaptureOnTheSameService() {
        val res = sequenceOf("src/main/res","app/src/main/res").map(::File).first { it.isDirectory }
        fun xml(folder: String) = File(res,"$folder/accessibility_service_config.xml").readLines().map { it.trim() }
        val legacy = xml("xml")
        val newer = xml("xml-v34")
        val feature = "android:canTakeScreenshot=\"true\""
        for (sdk in 30..33) {
            val folder = "xml-v$sdk"
            if (File(res,"$folder/accessibility_service_config.xml").isFile)
                assertFalse(folder,xml(folder).contains(feature))
        }
        assertFalse(legacy.contains(feature))
        assertTrue(newer.contains(feature))
        assertEquals(legacy,newer-feature)
    }
}

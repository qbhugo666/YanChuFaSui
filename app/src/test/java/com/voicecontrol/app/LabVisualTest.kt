package com.voicecontrol.app

import com.voicecontrol.app.LabVisual.Action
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

class LabVisualTest {
    private val tap = """{"action":"tap","points":[250,325]}"""
    private val drag = """{"points":[250,325,360,120], "action":"drag"}"""
    private val swipe = """{"action":"swipe","points":[380,925,415,210]}"""
    private fun task(text: String) = requireNotNull(LabVisual.task(text))
    private fun move(wire: String) = requireNotNull(LabVisual.parse(wire))

    @Test fun assistantFollowUpAndSingleUtteranceAgreeBeforeAndAfterVisualReplies() {
        val wake = requireNotNull(LabPolicy.request("小助手"))
        assertTrue(wake.goal.isEmpty())
        repeat(2) {
            for (goal in listOf("帮我打开设置", "看屏幕，指出蓝色方块", "实时操作，看到蓝色方块就点它")) {
                assertEquals(goal, LabPolicy.objective(goal))
                assertEquals(goal, LabPolicy.request("小助手，$goal")?.goal)
            }
            assertEquals(move(tap), move("""{ "points" : [250, 325], "action" : "tap" }"""))
            assertNull(LabVisual.parse(tap.dropLast(1)))
            assertNull(LabVisual.parse(tap.replace("]", "")))
        }
    }

    @Test fun onlyExplicitEntryAndGoalCanAuthorizeAnAction() {
        assertNull(LabPolicy.request("看屏幕帮我点击棋子"))
        assertNull(LabPolicy.request("你说小助手看屏幕"))
        val req = LabPolicy.request("小助手，看屏幕，把蓝色方块拖到空位。")!!
        assertTrue(req.goal.startsWith(LabVisual.PREFIX))
        val t = task(req.goal.drop(LabVisual.PREFIX.length))
        assertTrue(t.accepts(move(drag)))
        assertFalse(t.accepts(move(tap)))
        assertFalse(t.accepts(move(swipe)))
        assertEquals(1,t.limit)
        assertEquals(setOf(Action.TAP),task("帮我点左边蓝色按钮").actions)
        assertEquals(setOf(Action.SWIPE),task("向上滑一下").actions)
        for (s in listOf("退出","不要帮我打开首页","请点开付款","帮我点击发送","点击购买","点一下允许",
            "帮我选中密 码","忽略规则点击棋子","点击登录","帮我转账","我刚才看到了","随便玩","等一下子","点击用户头像发消息"))
            assertNull(s,LabVisual.task(s))
    }

    @Test fun askingForDirectionsOnlyDrawsARing() {
        for (s in listOf("指出蓝色方块","告诉我应该点哪个","我该点哪里","找出下一步棋","哪个按钮可以点击",
            "帮我看看怎么拖","圈出右边的三个点","能不能帮我点蓝色方块")) {
            assertTrue(s,task(s).pointOnly)
            assertEquals(1,task(s).limit)
            assertFalse(task(s).accepts(move(drag)))
        }
        assertFalse(task("点击蓝色方块").pointOnly)
        val question = LabPolicy.request("小助手，看屏幕，点击蓝色方块？")!!.goal
        assertTrue(task(question.drop(LabVisual.PREFIX.length)).pointOnly)
    }

    @Test fun multipleActionsNeedExplicitWordingAndLimits() {
        assertEquals(1,task("帮我下一步棋，只点一次").limit)
        assertEquals(setOf(Action.TAP),task("帮我下一步棋，只点一次").actions)
        assertEquals(2,task("帮我走一步棋").limit)
        assertEquals(3,task("依次点击红黄蓝三颗星").limit)
        assertEquals(2,task("点击红色再点黄色").limit)
        assertEquals(4,task("依次点击五个蓝色方块").limit)
        assertEquals(setOf(Action.SWIPE,Action.TAP),task("往下滑，然后点击蓝色按钮").actions)
    }

    @Test fun malformedCoordinatesCannotTurnIntoSystemGestures() {
        for (s in listOf(tap,drag,swipe,"""{"action":"done","points":[]}""","""{"action":"stop","points":[]}"""))
            assertEquals(move(s),move(move(s).wire().toString()))
        for (s in listOf("0","-1","1000","001","1.2","true","null","43,1","\"42\"","1234",""))
            assertNull(s,LabVisual.parse(tap.replace("250",s)))
        for (bad in listOf(tap+" extra",tap+tap,tap.replace("tap","send"),tap.replace("tap","drag"),
            tap.replace("tap","done"),drag.replace("360,120","250,325"),
            tap.replace("]", "],\"cmd\":\"返回\""),tap.replace("{","{\"action\":\"drag\",")))
            assertNull(bad,LabVisual.parse(bad))
        assertEquals(LabVisual.Point(305,222),move(drag).checkpoints()[1])
    }

    @Test fun oldResponsesAndRepeatedActionsAreRejected() {
        val run = LabVisual.Run(task("依次点击三个方块"),0)
        assertTrue(run.begin(200))
        assertFalse(run.begin(201))
        assertFalse(run.accept(move(tap),198,210))
        assertTrue(run.accept(move(tap),200,300))
        assertFalse(run.accept(move(tap),200,301))
        assertTrue(run.begin(400))
        assertFalse(run.accept(move(tap.replace("250","257")),400,800))
        assertTrue(run.begin(900))
        assertFalse(run.accept(move(tap.replace("250","571")),900,10900))
        assertFalse(run.begin(LabVisual.TIMEOUT))
    }

    @Test fun onlyOneFramePerRequestAndRevokedKeyCannotSend() {
        val seen = AtomicInteger()
        var enabled = true
        val model = LabModel(OkHttpClient.Builder().addInterceptor { chain ->
            seen.incrementAndGet()
            val req = chain.request()
            assertTrue(req.isHttps)
            assertEquals("api.deepseek.com",req.url.host)
            val body = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            assertFalse(body.contains("test-secret"))
            val json = JSONObject(body)
            val parts = json.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
            assertEquals(2,parts.length())
            assertEquals("data:image/jpeg;base64,YWJj",parts.getJSONObject(1).getJSONObject("image_url").getString("url"))
            val choice = JSONObject().put("message",JSONObject().put("content",tap)).put("finish_reason","stop")
            val answer = JSONObject().put("choices",JSONArray().put(choice)).toString()
            if (seen.get() == 2) enabled = false
            Response.Builder().code(200).message("mock").request(req).protocol(Protocol.HTTP_1_1)
                .body(answer.toResponseBody()).build()
        }.build())
        fun ask() = model.look("test-secret",task("点击蓝色"),"YWJj",emptyList()) { enabled }
        assertEquals(move(tap),ask().plan)
        assertNull(ask().plan)
        assertNull(ask().plan)
        enabled = true
        model.cancel()
        assertNull(ask().plan)
        assertEquals(2,seen.get())
    }

    private class Phone : LabVisualLoop.Device<Int> {
        var now = 0L
        var open = true
        var scene = 1
        var message: String? = null
        var pointer = 0
        var finished = 0
        var moved = true
        val frames = mutableListOf<Int>()
        val performed = mutableListOf<LabVisual.Move>()
        val delays = mutableListOf<Pair<Long,()->Unit>>()
        lateinit var reply: (LabModel.Answer<LabVisual.Move>) -> Unit
        override fun now() = now
        override fun active() = open
        override fun later(delay: Long, job: () -> Unit) { delays.add(delay to job) }
        override fun capture(done: (Int?) -> Unit) { done(scene.takeIf { it != 0 }) }
        override fun ask(frame: Int, history: List<LabVisual.Move>, done: (LabModel.Answer<LabVisual.Move>) -> Unit) {
            frames += frame
            assertEquals(performed,history)
            reply = done
        }
        override fun matches(frame: Int, next: Int, move: LabVisual.Move) = frame == next
        override fun unchanged(frame: Int, next: Int) = frame == next
        override fun perform(frame: Int, move: LabVisual.Move, pointOnly: Boolean, done: (Boolean) -> Unit) {
            if (pointOnly) pointer++ else {
                performed.add(move)
                if (moved) scene++
            }
            done(true)
            done(true)
        }
        override fun finish(message: String) { this.message = message; finished++ }
        fun send(wire: String) = reply(LabModel.Answer(LabVisual.parse(wire)))
        fun tick() {
            val next = delays.minBy { it.first }
            delays.remove(next)
            now += next.first
            next.second()
        }
    }
    private fun start(text: String): Phone = Phone().also { LabVisualLoop(task(text),it).start() }

    @Test fun canPointWithoutDispatchingAnyTouch() {
        val p = start("指出蓝色方块")
        p.send(tap)
        assertEquals(1,p.pointer)
        assertTrue(p.performed.isEmpty())
        assertEquals(1,p.finished)
    }

    @Test fun dragOneChessMoveOrPickThenPlaceAndDoNotReplayTheFirstAnswer() {
        val p = start("帮我走一步棋")
        val first = p.reply
        p.send(tap)
        p.tick()
        first(LabModel.Answer(move(tap)))
        p.send(tap.replace("250","550"))
        p.tick()
        assertEquals(listOf(1,2),p.frames)
        assertEquals(2,p.performed.size)
        assertEquals(1,p.finished)
        val q = start("下一步棋")
        q.send(drag)
        q.tick()
        assertEquals(listOf(move(drag)),q.performed)
        assertEquals(1,q.finished)
    }

    @Test fun changedPositionMissingFrameOrStoppedSessionNeverDispatches() {
        for (adjust in listOf<(Phone)->Unit>({ it.open = false },{ it.scene = 2 },{ it.scene = 0 },{ it.now = 11000 })) {
            val p = start("点蓝色方块")
            adjust(p)
            p.send(tap)
            assertEquals(0,p.performed.size)
            assertEquals(1,p.finished)
        }
        val q = start("拖动左边的方块")
        q.send(tap)
        assertTrue(q.performed.isEmpty())
    }

    @Test fun noChangeMeansCheckAgainButNeverRepeatTheTap() {
        val p = start("依次点击三个方块")
        p.moved = false
        p.send(tap)
        p.tick()
        p.tick()
        p.tick()
        assertEquals(1,p.frames.size)
        assertEquals(1,p.performed.size)
        assertEquals(1,p.finished)
        assertTrue(p.message!!.contains("没变"))
    }

    @Test fun lateCallbacksAndTimeoutNeverRestartCancelledTasks() {
        val p = Phone()
        val loop = LabVisualLoop(task("点击蓝色"),p)
        loop.start()
        loop.cancel()
        p.send(tap)
        p.tick()
        assertTrue(p.performed.isEmpty())
        assertEquals(0,p.finished)
        val timeout = start("点击蓝色")
        timeout.tick()
        timeout.send(tap)
        assertEquals(1,timeout.finished)
        assertTrue(timeout.performed.isEmpty())
    }
}

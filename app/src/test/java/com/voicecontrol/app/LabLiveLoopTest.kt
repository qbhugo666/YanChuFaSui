package com.voicecontrol.app

import com.voicecontrol.app.LabVisual.Action
import com.voicecontrol.app.LabVisual.Move
import org.junit.Assert.*
import org.junit.Test
import java.util.PriorityQueue

/** 虚拟时间。网络回包、场景变化、系统手势完成分别推进，不需要打开手机或上传图片。 */
class LabLiveLoopTest {
    private val tap = """{"action":"tap","points":[260,350]}"""
    private val tap2 = tap.replace("260","592")
    private val wait = """{"action":"wait","points":[]}"""
    private val drag = """{"action":"drag","points":[110,140,230,325]}"""
    private val goal = "看到蓝色方块就点它"

    private class Sim : LabVisualLoop.Device<Int> {
        var clock = 0L
        var open = true
        var page = 1
        var duration = 0L
        var effect = true
        var finishReason = ""
        var stops = 0
        var captures = 0
        var requests = mutableListOf<Int>()
        var actions = mutableListOf<Pair<Int,Move>>()
        var circles = 0
        var events = PriorityQueue<Pair<Long,()->Unit>>(compareBy { it.first })
        lateinit var output: (LabModel.Answer<Move>) -> Unit
        override fun now() = clock
        override fun active() = open
        override fun later(delay: Long, job: () -> Unit) { events.add(clock+delay to job) }
        override fun capture(done: (Int?) -> Unit) {
            val found = page.takeIf { it > 0 }
            captures++
            if (duration == 0L) done(found) else later(duration) { done(found) }
        }
        override fun ask(frame: Int, history: List<Move>, done: (LabModel.Answer<Move>) -> Unit) {
            assertEquals(actions.map { it.second },history)
            requests.add(frame)
            output = done
        }
        override fun matches(frame: Int, next: Int, move: Move) = frame == next
        override fun unchanged(frame: Int, next: Int) = frame == next
        override fun effect(frame: Int, next: Int, move: Move) = effect && frame != next
        override fun perform(frame: Int, move: Move, pointOnly: Boolean, done: (Boolean) -> Unit) {
            if (pointOnly) circles++ else actions.add(frame to move)
            later(80L) { done(true); done(true) }
        }
        override fun finish(message: String) { finishReason = message; stops++ }
        fun send(json: String) { output(LabModel.Answer(LabVisual.parse(json))) }
        fun advance(ms: Long) {
            val target = clock+ms
            while ((events.peek()?.first ?: Long.MAX_VALUE) <= target) {
                val e = events.remove()
                clock = e.first
                e.second()
            }
            clock = target
        }
    }
    private fun request(goal: String) = requireNotNull(LabVisual.task(goal,true))
    private fun start(text: String = goal) = Sim().also { LabLiveLoop(request(text),it).start() }

    @Test fun triggerNeedsBothAssistantAndExactRealtimePrefix() {
        assertNull(LabPolicy.request("实时操作，点蓝色"))
        assertNull(LabVisual.screenPrefix("不要实时操作"))
        assertNull(LabVisual.screenPrefix("帮我实时操作"))
        val cmd = LabPolicy.request("小助手，实时操作，看到蓝色方块就点它")!!
        assertEquals(LabVisual.REALTIME,LabVisual.screenPrefix(cmd.goal))
        assertEquals(LabVisual.PREFIX,LabVisual.screenPrefix("看屏幕，帮我拖动"))
        val t = request(cmd.goal.drop(LabVisual.REALTIME.length))
        assertEquals(setOf(Action.TAP),t.actions)
        assertEquals(LabLiveLoop.MAX_ACTIONS,t.limit)
        assertTrue(t.realtime)
        assertFalse(t.pointOnly)
        assertEquals(1,request("点击蓝色一次").limit)
        assertEquals(2,request("帮我走一步棋").limit)
        assertTrue(request("帮我走一步棋").oneChessMove)
        assertFalse(request("帮我下完这盘棋").oneChessMove)
        assertEquals(LabLiveLoop.MAX_ACTIONS,request("帮我下完这盘棋").limit)
        assertEquals(2,request("点蓝色然后再点红色").limit)
        assertTrue(request("帮我玩拼图").accepts(LabVisual.parse(drag)!!))
        assertNull(LabVisual.task("帮我玩拼图并点购买",true))
    }

    @Test fun movingTargetsOnlySendNewestPictureAndNeverExecuteOldResponse() {
        val p = start()
        val old = p.output
        for (page in 2..5) { p.page = page; p.advance(500) }
        assertEquals(5,p.captures)
        assertEquals(listOf(1),p.requests)
        p.send(tap)
        assertTrue(p.actions.isEmpty())
        assertEquals(listOf(1,5),p.requests)
        old(LabModel.Answer(LabVisual.parse(tap)))
        p.send(tap2)
        assertTrue(p.actions.isEmpty())
        p.advance(500)
        assertEquals(listOf(5),p.actions.map { it.first })
        assertEquals(592,p.actions.single().second.start!!.x)
    }

    @Test fun waitDoesNotResendIdenticalFramesAndAutomaticallyResumesOnChange() {
        val p = start()
        p.send(wait)
        p.advance(6000)
        assertEquals(listOf(1),p.requests)
        assertTrue(p.captures > 10)
        p.page = 2
        p.advance(500)
        assertEquals(listOf(1,2),p.requests)
        p.send(tap)
        p.advance(500)
        assertEquals(1,p.actions.size)
        p.page = 3
        p.advance(440)
        assertEquals(listOf(1,2,3),p.requests)
        p.send(tap2)
        p.advance(500)
        assertEquals(listOf(2,3),p.actions.map { it.first })
        p.page = 4
        p.advance(440)
        p.send("""{"action":"done","points":[]}""")
        p.advance(50000)
        assertEquals(1,p.stops)
        assertEquals(2,p.actions.size)
    }

    @Test fun oneSmallClockAnimationCannotLeadToAnotherTap() {
        val p = start()
        p.effect = false
        p.send(tap)
        p.advance(500)
        for (i in 2..8) { p.page = i; p.advance(500) }
        assertEquals(1,p.requests.size)
        assertEquals(1,p.actions.size)
        assertTrue(p.finishReason.contains("未重复"))
    }

    @Test fun cannotTakeOverAfterPauseWindowLossOrDisconnection() {
        for (alter in listOf<(Sim)->Unit>({it.open=false},{it.page=0},{it.advance(8000)})) {
            val p = start()
            alter(p)
            p.send(tap)
            p.advance(1000)
            assertEquals(1,p.stops)
            assertTrue(p.actions.isEmpty())
        }
        val p = Sim()
        val loop = LabLiveLoop(request(goal),p)
        loop.start()
        p.duration = 200
        p.advance(520)
        loop.cancel()
        p.send(tap)
        p.advance(60000)
        assertEquals(1,p.requests.size)
        assertTrue(p.actions.isEmpty())
    }

    @Test fun stopAndInvalidResponseNeverDispatch() {
        for (wire in listOf("""{"action":"stop","points":[]}""",drag,"invalid",tap.replace("350","1111"))) {
            val p = start()
            p.send(wire)
            p.advance(60000)
            assertTrue(p.actions.isEmpty())
            assertEquals(1,p.stops)
        }
    }

    @Test fun oneVoiceActionAndChessAreNotUpgradedToFreePlay() {
        val p = start("点击蓝色一次")
        p.send(tap)
        p.advance(500)
        p.page++
        p.advance(500)
        assertEquals(1,p.stops)
        assertEquals(1,p.actions.size)
        assertEquals(1,p.requests.size)
        val chess = start("帮我走一步棋")
        chess.send(drag)
        chess.advance(500)
        chess.page++
        chess.advance(500)
        assertEquals(1,chess.stops)
        assertEquals(1,chess.actions.size)
    }

    @Test fun observationModeCanNeverConvertAMarkerIntoATap() {
        val p = start("指出红色方块")
        p.send(tap)
        p.advance(45000)
        assertEquals(1,p.circles)
        assertEquals(1,p.stops)
        assertTrue(p.actions.isEmpty())
    }

    @Test fun idleTimePictureBudgetAndActionBudgetAllStopIndependently() {
        val idle = start()
        idle.send(wait)
        idle.advance(45000)
        assertEquals(1,idle.stops)
        assertEquals(1,idle.requests.size)
        val watching = start()
        repeat(16) {
            watching.send(wait)
            watching.page++
            watching.advance(500)
        }
        assertEquals(16,watching.requests.size)
        assertEquals(1,watching.stops)
        val doing = start()
        repeat(12) {
            doing.send(if (it%2==0) tap else tap2)
            doing.advance(500)
            doing.page++
            doing.advance(440)
        }
        assertEquals(12,doing.actions.size)
        assertEquals(1,doing.stops)
    }
}

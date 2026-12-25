package com.voicecontrol.app

import org.json.JSONArray
import org.json.JSONObject

/** 只在「小助手」明确要求看屏或实时操作后处理。屏幕和模型都不能改变用户允许的动作种类。 */
internal object LabVisual {
    const val PREFIX = "看屏幕"
    const val REALTIME = "实时操作"
    fun screenPrefix(goal: String) = when {
        goal.startsWith(REALTIME) -> REALTIME
        goal.startsWith(PREFIX) -> PREFIX
        else -> null
    }
    const val TIMEOUT = 35_000L
    const val MAX_REPLY_AGE = 10_000L
    const val MAX_STEPS = 4

    enum class Action { TAP, DRAG, SWIPE, WAIT, DONE, STOP }
    data class Point(val x: Int, val y: Int)
    data class Move(val action: Action, val start: Point? = null, val end: Point? = null) {
        fun wire(): JSONObject {
            val points = JSONArray()
            for (p in listOfNotNull(start,end)) points.put(p.x).put(p.y)
            return JSONObject().put("action",action.name.lowercase()).put("points",points)
        }
        fun checkpoints(): List<Point> {
            val a = start ?: return emptyList()
            val b = end ?: return listOf(a)
            return listOf(a, Point((a.x+b.x)/2,(a.y+b.y)/2), b)
        }
    }
    data class Task(val goal: String, val actions: Set<Action>, val limit: Int, val pointOnly: Boolean,
                    val realtime: Boolean = false) {
        fun accepts(move: Move) = move.action in actions
        val oneChessMove get() = chess.containsMatchIn(goal) && !(realtime && fullGame.containsMatchIn(goal))
    }

    // 以动作为准。「相册」「消息」等名称可以是要在屏幕上找的入口。
    private val unsafe = Regex("停止|暂停|算了|别|不[要用去点]|(?<!能)不能|禁止|关掉|开关|勾选|输入|粘贴|转发|下载|跳转|复制|收款|购买|兑换|结算|领取|充值|抽奖|删|同意|允许|拒绝|授权|分享|提交|发帖|发给|注册|退出|交易|订阅|支付|赞赏|验证码|提现|密码|解锁|清除|移除|关机|重启|[\\p{Cf}\\p{Cc}]")
    private val chess = Regex("走一[步手]棋|下(?:一[步手])?棋|落子|移动棋子|下一[颗枚]子")
    private val sequence = Regex("然后(?:再)?|接着(?:再)?|再[把点拖选滑划找]")
    private val multiple = Regex("依次|逐个|连续|挨个")
    private val count = Regex("([一二两三四五六七八九十0-9])(?:个|次|颗|块|枚|步|下)")
    private val single = Regex("一次|只点|只拖|只滑|只划|只选|只按|仅点|仅拖")
    private val point = Regex("指给我看|指出|标出|指一下|指一指|圈出|找出|定位|在哪|哪[个里边儿块颗一步]|怎么|如何|告诉我|能不能|可不可以|是否|[吗呢]$|[?？]")
    private val tap = Regex("点击|轻点|点开|点一下|帮我点|选中|选择|打开|按一下|^点|再点")
    private val drag = Regex("拖|挪到|移动到|移到|连线|拼图")
    private val swipe = Regex("滑|划|翻页|翻到|翻[一上下]|滚动")

    // 识别器可能给称呼和目标之间补逗号。保留问号和否定词，不从句子中间截出指令。
    private val pause = Regex("[ ，,　]+")
    internal fun spoken(text: String) = text.replace(pause, "").trim('。','！','!','.')
    private val tapRequest = Regex(
        """(?:请你?|麻烦你?|劳驾你?|你)?(?:帮我|给我|替我)?(?:再)?(?:点开|点击|点按|轻点|打开|点)(?:一下)?(.+)"""
    )
    private val visualCue = Regex(
        """^(?:旁边|旁侧|[左右][上下][角方]|[上下左右][边侧面方]|中间|正中|[顶底]部|最[上下左右前后]|屏幕上|画面中|列表里|第[一二三四五六七八九十0-9]+[行排列]|[这那]一?[个款项张件条幅块只本].|[一-鿿]{1,3}色(?:的|[这那]|按钮|图标|方块))"""
    )

    internal fun describedTap(words: String): Boolean {
        val target = tapRequest.matchEntire(words)?.groupValues?.get(1) ?: return false
        return visualCue.containsMatchIn(target) && !sequence.containsMatchIn(words) &&
            !multiple.containsMatchIn(words)
    }

    private val fullGame = Regex("连续.{0,4}下棋|一直.{0,4}下棋|下(?:完|这|一){1,3}[盘局]棋")
    private val game = Regex("玩.{0,8}(?:游戏|拼图|消消乐|棋|华容道|连连看)|帮我过这[一]?关")
    private val watching = Regex("每次|每当|出现|看到.+就|看见.+就|一直|不断|持续|直到|反复")
    fun task(raw: String, realtime: Boolean = false): Task? {
        if (raw.length !in 2..88) return null
        val text = spoken(LabPolicy.clean(raw))
        if (!LabPolicy.canAsk(text) || LabNavigatorRules.injection(text) || unsafe.containsMatchIn(text)) return null
        if (point.containsMatchIn(raw) || point.containsMatchIn(text)) return Task(text,setOf(Action.TAP),1,true,realtime)
        // 明确指向画面上一个目标时，只准点一次。目标名中的「滑」「拖」等字不增加其他手势。
        if (!realtime && describedTap(text)) return Task(text,setOf(Action.TAP),1,false)
        val board = chess.containsMatchIn(text)
        val play = realtime && (game.containsMatchIn(text) || fullGame.containsMatchIn(text))
        val watch = realtime && watching.containsMatchIn(text)
        val actions = mutableSetOf<Action>()
        if (board || play || tap.containsMatchIn(text) || watch && "点" in text) actions.add(Action.TAP)
        if (board || play || drag.containsMatchIn(text)) actions.add(Action.DRAG)
        if (swipe.containsMatchIn(text) || play && "拼图" !in text && "棋" !in text) actions.add(Action.SWIPE)
        when {
            "只点" in text || "只选" in text || "仅点" in text -> actions.retainAll(setOf(Action.TAP))
            "只拖" in text || "仅拖" in text -> actions.retainAll(setOf(Action.DRAG))
        }
        if (actions.isEmpty()) return null
        val amount = count.find(text)?.groupValues?.get(1)?.let { n ->
            when (n) {
                "一" -> 1
                "二","两" -> 2
                "三" -> 3
                "四" -> 4
                else -> n.toIntOrNull() ?: MAX_STEPS
            }
        }
        val cap = if (realtime) LabLiveLoop.MAX_ACTIONS else MAX_STEPS
        val limit = when {
            single.containsMatchIn(text) -> 1
            board && !(realtime && fullGame.containsMatchIn(text)) -> 2 // 一步棋至多选子、落子两次点击，或单次拖动。
            multiple.containsMatchIn(text) -> (amount ?: cap).coerceIn(1,cap)
            watch || play -> amount?.coerceIn(1,cap) ?: cap
            sequence.containsMatchIn(text) -> (1 + sequence.findAll(text).count()).coerceAtMost(cap)
            else -> 1
        }
        return Task(text,actions,limit,false,realtime)
    }

    // 拒绝额外字段、重复键、小数、字符串坐标和越界。Android 的 JSONObject 会宽松接受其中一些。
    // Android ICU 不接受裸的右花括号。只在收到看屏回复时编译，避免影响普通「小助手」口令。
    private val shape by lazy { Regex("""\{\s*"action"\s*:\s*"(tap|drag|swipe|wait|done|stop)"\s*,\s*"points"\s*:\s*\[([0-9,\s]*)\]\s*\}""") }
    private val reversed by lazy { Regex("""\{\s*"points"\s*:\s*\[([0-9,\s]*)\]\s*,\s*"action"\s*:\s*"(tap|drag|swipe|wait|done|stop)"\s*\}""") }
    private val coordinate by lazy { Regex("[1-9][0-9]{0,2}") }
    fun parse(raw: String): Move? {
        if (raw.length !in 2..200) return null
        val text = raw.trim()
        val (name,body) = shape.matchEntire(text)?.destructured?.let { (a,b) -> a to b }
            ?: reversed.matchEntire(text)?.destructured?.let { (b,a) -> a to b } ?: return null
        val action = Action.valueOf(name.uppercase())
        val numbers = if (body.isBlank()) emptyList() else body.split(',').map {
            val n = it.trim()
            if (!coordinate.matches(n)) return null
            n.toInt()
        }
        val size = when (action) {
            Action.TAP -> 2
            Action.SWIPE, Action.DRAG -> 4
            else -> 0
        }
        if (numbers.size != size) return null
        if (size == 0) return Move(action)
        val start = Point(numbers[0],numbers[1])
        if (size == 2) return Move(action,start)
        val end = Point(numbers[2],numbers[3])
        if (close(start,end,12)) return null
        return Move(action,start,end)
    }
    private fun close(a: Point?, b: Point?, tolerance: Int) = when {
        a == null || b == null -> a == b
        else -> kotlin.math.abs(a.x-b.x) <= tolerance && kotlin.math.abs(a.y-b.y) <= tolerance
    }

    /** 只保存动作和时间。模型只能为当前帧建议一步，旧回复和重复落点均不再派发。 */
    class Run(val task: Task, private val started: Long) {
        private val moves = mutableListOf<Move>()
        val history get() = moves.toList()
        private var pending: Long? = null
        fun active(now: Long) = now - started in 0L until TIMEOUT
        fun more() = moves.size < task.limit && !(task.oneChessMove && moves.any { it.action == Action.DRAG })
        fun begin(at: Long): Boolean {
            if (pending != null || !active(at) || !more()) return false
            pending = at
            return true
        }
        fun accept(move: Move, at: Long, now: Long): Boolean {
            if (pending != at) return false
            pending = null
            if (!active(now) || now-at !in 0L until MAX_REPLY_AGE || !task.accepts(move) || !more()) return false
            if (chess.containsMatchIn(task.goal) && moves.isNotEmpty() && move.action != Action.TAP) return false
            if (moves.any { close(it.start,move.start,20) && close(it.end,move.end,20) }) return false
            moves += move
            return true
        }
    }
}

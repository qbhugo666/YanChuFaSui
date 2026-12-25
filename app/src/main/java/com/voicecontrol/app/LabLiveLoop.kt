package com.voicecontrol.app

/**
 * 连续模式，所有回调回到主线程。取图不等模型，但模型同时只看一张，慢时跳过中间帧。
 * 每次手势只使用最新画面，动作结束后重新取图，不允许手势之前的回调越过这条边界。
 */
internal class LabLiveLoop<F : Any>(
    private val task: LabVisual.Task,
    private val phone: LabVisualLoop.Device<F>
) : LabSessionLoop {
    companion object {
        const val MAX_ACTIONS = 12
        const val MAX_IMAGES = 16
        const val TIMEOUT = 45_000L
        const val INTERVAL = 500L
        private const val FRESH = 230L
        private const val MAX_LAG = 6500L
    }
    private data class Picture<F>(val frame: F, val at: Long)
    private val history = mutableListOf<LabVisual.Move>()
    private val start = phone.now()
    private var ended = false
    private var started = false
    private var sent = 0
    private var generation = 0
    private var viewing: Picture<F>? = null
    private var latest: Picture<F>? = null
    private var thinking = false
    private var pending: LabVisual.Move? = null
    private var checking: Picture<F>? = null
    private var unchangedCount = 0

    override fun start() {
        if (started || ended) return
        started = true
        phone.later(TIMEOUT) { stop("实时操作已到时") }
        poll()
    }
    override fun cancel() {
        ended = true
        generation++
        viewing = null
        latest = null
        checking = null
        pending = null
    }
    private fun stop(reason: String) {
        if (ended) return
        cancel()
        phone.finish(reason)
    }
    private fun valid(): Boolean {
        if (ended) return false
        if (phone.now()-start !in 0L until TIMEOUT) stop("实时操作已到时")
        else if (!phone.active()) stop("实时操作已停止")
        return !ended
    }

    private fun poll() {
        if (!valid()) return
        val stamp = ++generation
        val at = phone.now()
        phone.capture { frame ->
            if (stamp != generation || !valid()) return@capture
            val ticket = ++generation
            if (frame == null) return@capture stop("窗口已变化，停止看屏")
            if (phone.now()-at > 950L) return@capture stop("读取画面超时")
            val picture = Picture(frame,at)
            latest = picture
            onPicture(picture)
            if (ticket == generation && valid()) {
                phone.later((INTERVAL-(phone.now()-at)).coerceAtLeast(50L)) {
                    if (ticket == generation) poll()
                }
            }
        }
    }

    private fun onPicture(picture: Picture<F>) {
        val previous = checking
        if (previous != null) {
            // 只有落点附近也发生变化，才允许依据新图继续，不把角落的计时器当成成功。
            if (!phone.effect(previous.frame,picture.frame,history.last())) {
                if (++unchangedCount >= 3) stop("目标没变，未重复操作")
                return
            }
            checking = null
            val boardDone = task.oneChessMove && (history.size >= 2 || history.last().action == LabVisual.Action.DRAG)
            if (history.size >= task.limit || boardDone) return stop("操作已结束，请核对画面")
        }
        if (thinking) return
        val old = viewing
        if (old != null) {
            val action = pending
            if (action != null) {
                if (phone.now()-old.at > MAX_LAG) return stop("响应太慢，已停止")
                if (old === picture) return
                if (phone.now()-picture.at > 600L) return stop("实时画面延迟，已停止")
                pending = null
                if (phone.matches(old.frame,picture.frame,action)) {
                    perform(picture,action)
                    return
                }
                // 目标已移走，丢弃旧坐标，只允许模型重看新图。
            } else if (phone.unchanged(old.frame,picture.frame)) return
        }
        if (sent >= MAX_IMAGES) return stop("已达到本次看图上限")
        viewing = picture
        thinking = true
        val number = ++sent
        phone.progress(sent,history.size,false)
        phone.ask(picture.frame,history.toList()) { answer ->
            if (!valid() || !thinking || viewing !== picture || number != sent) return@ask
            thinking = false
            val move = answer.plan
            when {
                move == null -> return@ask stop(answer.error ?: "AI 没有返回可用的位置")
                move.action == LabVisual.Action.STOP -> return@ask stop("目标不明确，已停止")
                move.action == LabVisual.Action.DONE -> return@ask stop("助手已停，请核对画面")
                move.action == LabVisual.Action.WAIT -> phone.progress(sent,history.size,true)
                !task.accepts(move) -> return@ask stop("与口令不符，已停止")
                task.oneChessMove && history.isNotEmpty() && move.action != LabVisual.Action.TAP ->
                    return@ask stop("棋盘操作已停止")
                else -> pending = move
            }
            // 只用刚取到的画面，否则等下一张。正在取图时不可跨过手势继续派发。
            val fresh = latest
            if (fresh != null && fresh !== picture && phone.now()-fresh.at in 0..FRESH)
                onPicture(fresh)
        }
    }

    private fun perform(picture: Picture<F>, move: LabVisual.Move) {
        if (!valid()) return
        val stamp = ++generation
        latest = null
        viewing = null
        phone.perform(picture.frame,move,task.pointOnly) completed@{ ok ->
            if (stamp != generation || !valid()) return@completed
            generation++
            if (!ok) return@completed stop("手势未完成，已停止")
            if (task.pointOnly) return@completed stop("已标出位置，没有点击")
            history.add(move)
            checking = picture
            unchangedCount = 0
            phone.progress(sent,history.size,true)
            phone.later(360L,::poll)
        }
    }
}

package com.voicecontrol.app

internal interface LabJob {
    fun start()
    fun cancel()
    val speech: LabSpeechHold
}

/** 每项任务独立持有。收音线程只能延长已开始的等待，不会把上一句话的尾音带到新任务。 */
internal class LabSpeechHold {
    @Volatile private var until = 0L
    fun start(now: Long) { until = now + 1800L }
    fun extend(now: Long) { if (now < until) start(now) }
    fun remaining(now: Long) = (until - now).coerceAtLeast(0L)
}

internal interface LabSessionLoop {
    fun start()
    fun cancel()
}

/** 每一步都等到新画面。对同一帧只接受一次答复，迟到、取消、重复的回调一律丢弃。 */
internal class LabVisualLoop<F : Any>(
    private val task: LabVisual.Task,
    private val device: Device<F>
) : LabSessionLoop {
    interface Device<F> {
        fun now(): Long
        fun active(): Boolean
        fun later(delay: Long, job: () -> Unit)
        fun capture(done: (F?) -> Unit)
        fun ask(frame: F, history: List<LabVisual.Move>, done: (LabModel.Answer<LabVisual.Move>) -> Unit)
        fun matches(frame: F, next: F, move: LabVisual.Move): Boolean
        fun unchanged(frame: F, next: F): Boolean
        fun effect(frame: F, next: F, move: LabVisual.Move) = !unchanged(frame,next)
        fun progress(sent: Int, moves: Int, waiting: Boolean) {}
        fun perform(frame: F, move: LabVisual.Move, pointOnly: Boolean, done: (Boolean) -> Unit)
        fun finish(message: String)
    }

    private val run = LabVisual.Run(task,device.now())
    private var ticket = 0
    private var ended = false

    override fun start() {
        if (ended || ticket > 0) return
        device.later(LabVisual.TIMEOUT) { stop("看屏超时，已停止") }
        capture(::plan)
    }

    override fun cancel() { ended = true }
    private fun stop(message: String) {
        if (ended) return
        ended = true
        device.finish(message)
    }

    private fun valid(): Boolean {
        if (ended) return false
        if (!run.active(device.now()) || !device.active()) {
            stop("画面或权限已变化，已停止")
            return false
        }
        return true
    }

    private fun <T> once(action: (T) -> Unit): (T) -> Unit {
        val expected = ++ticket
        return { value ->
            if (expected == ticket && valid()) {
                ticket++
                action(value)
            }
        }
    }

    private fun capture(use: (F) -> Unit) {
        if (!valid()) return
        device.capture(once { frame ->
            if (frame == null) stop("窗口已变化，停止看屏") else use(frame)
        })
    }

    private fun plan(frame: F) {
        val time = device.now()
        if (!run.begin(time)) return stop("已到操作上限")
        device.ask(frame,run.history,once { answer ->
            val move = answer.plan
            when {
                move == null -> stop(answer.error ?: "AI 没有返回可用的位置")
                move.action == LabVisual.Action.STOP -> stop("目标不明确，已停止")
                move.action == LabVisual.Action.DONE -> stop("助手已停，请核对画面")
                !task.accepts(move) -> stop("与口令不符，已停止")
                else -> capture { fresh ->
                    if (!device.matches(frame,fresh,move)) stop("目标位置变了，已停止")
                    else if (!run.accept(move,time,device.now())) stop("动作重复或超时，已停止")
                    else perform(fresh,move)
                }
            }
        })
    }

    private fun perform(before: F, move: LabVisual.Move) {
        if (!valid()) return
        device.perform(before,move,task.pointOnly,once { ok ->
            when {
                !ok -> stop("手势未完成，已停止")
                task.pointOnly -> stop("已标出位置，没有点击")
                else -> verify(before,move,secondLook = false)
            }
        })
    }

    private fun verify(before: F, move: LabVisual.Move, secondLook: Boolean) {
        device.later(if (secondLook) 520L else 360L) {
            capture { after ->
                when {
                    device.effect(before,after,move) -> {
                        if (run.more()) plan(after) else stop("画面已变化，请核对结果")
                    }
                    secondLook -> stop("画面没变，未重复操作")
                    else -> verify(before,move,secondLook = true)
                }
            }
        }
    }
}

package com.voicecontrol.app

import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executor

/** 看屏幕与实时操作共用同一个执行入口。模型无权调用系统动作、键盘或本机语音口令。 */
internal class LabScreenTask(
    private val service: VoiceControlService,
    private val request: LabVisual.Task,
    private val bound: Pair<String,Int>,
    private val worker: Executor,
    private val live: () -> Boolean,
    private val allowAction: () -> Boolean,
    private val result: (String) -> Unit
) : LabJob, LabVisualLoop.Device<LabViewFrame> {
    private val handler = Handler(Looper.getMainLooper())
    private val loop: LabSessionLoop = if (request.realtime) LabLiveLoop(request,this) else LabVisualLoop(request,this)
    private val origin = VoiceControlService.motionPage()
    private val model = LabModel.phone(service)

    private fun report(text: String) {
        if (request.realtime) VoiceControlService.setBarStatus(text)
        else VoiceControlService.assistantMessage(text)
    }
    private var sentGesture = false
    private var geometry: LabViewFrame.Area? = null
    @Volatile private var canceled = false
    override val speech = LabSpeechHold()

    override fun now() = SystemClock.elapsedRealtime()
    override fun active() = !canceled && live() &&
        VoiceControlService.labService() === service && LabSettings.screenEnabled(service)

    private fun bound() = active() && origin != null && origin === VoiceControlService.motionPage() &&
        LabViewFrame.activeWindow(service) == bound
    private fun check(job: () -> Unit) {
        if (canceled) return
        try {
            if (active()) job() else finish("看屏操作已停止")
        } catch (_: Exception) { finish("当前画面不可用") }
    }

    override fun start() = check {
        if (request.realtime) VoiceControlService.setBarStatus("实时操作")
        loop.start()
    }

    override fun later(delay: Long, job: () -> Unit) {
        handler.postDelayed({ check(job) },delay)
    }

    override fun cancel() {
        if (canceled) return
        canceled = true
        loop.cancel()
        model.cancel()
        handler.removeCallbacksAndMessages(null)
        if (request.realtime) VoiceControlService.updateBar("操作结束")
    }

    override fun finish(message: String) {
        if (canceled) return
        cancel()
        result(message)
    }

    override fun capture(done: (LabViewFrame?) -> Unit) {
        if (!bound()) return finish(if (sentGesture) "操作后页面已变化" else "应用已切换（未执行）")
        val page = VoiceControlService.motionPage() ?: return finish("页面不可用")
        LabViewFrame.capture(service,worker,{ active() && VoiceControlService.motionPage() === page },
            lowLatency = request.realtime, failed = ::finish) { frame ->
            check {
                if (page !== VoiceControlService.motionPage() || frame?.owner != bound.first ||
                    frame.windowId != bound.second || geometry?.let { it != frame.area } == true) {
                    done(null)
                } else {
                    geometry = frame.area
                    done(frame)
                }
            }
        }
    }

    override fun ask(frame: LabViewFrame, history: List<LabVisual.Move>,
                     done: (LabModel.Answer<LabVisual.Move>) -> Unit) {
        val page = VoiceControlService.motionPage()
        if (page == null || page !== origin || !frame.current(service))
            return finish("页面已切换（操作已停止）")
        worker.execute {
            val key = runCatching { if (active()) LabSettings.aiKey(service,model.profile) else null }.getOrNull()
            val answer = if (key == null) LabModel.Answer<LabVisual.Move>(error = "请检查 AI 密钥")
                else model.look(key,request,frame.jpeg,history) {
                    active() && page === VoiceControlService.motionPage() && frame.current(service)
                }
            later(0) {
                if (page !== VoiceControlService.motionPage() || !frame.current(service)) finish("页面已切换（操作已停止）")
                else done(answer)
            }
        }
    }

    override fun matches(frame: LabViewFrame, next: LabViewFrame, move: LabVisual.Move) =
        move.checkpoints().all { frame.matches(next,it.x,it.y) }

    override fun unchanged(frame: LabViewFrame, next: LabViewFrame) = frame.sameScene(next)

    override fun effect(frame: LabViewFrame, next: LabViewFrame, move: LabVisual.Move) =
        when (move.action) {
            LabVisual.Action.SWIPE -> !frame.sameScene(next)
            else -> listOfNotNull(move.start,move.end).any { frame.changedAt(next,it.x,it.y) }
        }

    override fun progress(sent: Int, moves: Int, waiting: Boolean) = Unit

    override fun perform(frame: LabViewFrame, move: LabVisual.Move, pointOnly: Boolean, done: (Boolean) -> Unit) {
        val delay = speech.remaining(now())
        if (delay > 0) {
            // 恢复时用新截图重新核对落点，绝不补发已经派发过的手势。
            later(delay) {
                capture { next ->
                    if (next == null || !matches(frame,next,move)) done(false)
                    else perform(next,move,pointOnly,done)
                }
            }
            return
        }
        val a = move.start ?: return done(false)
        val b = move.end ?: a
        val start = frame.point(a.x,a.y) ?: return done(false)
        val end = frame.point(b.x,b.y) ?: return done(false)
        if (!active() || !frame.current(service) || origin !== VoiceControlService.motionPage()) return done(false)
        if (pointOnly) return done(LabPointer.show(service,start,end,1500L))
        val duration = when (move.action) {
            LabVisual.Action.TAP -> 70L
            LabVisual.Action.DRAG -> 580L
            LabVisual.Action.SWIPE -> 315L
            else -> return done(false)
        }
        val path = Path().apply {
            moveTo(start.first,start.second)
            lineTo(end.first,end.second)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path,0,duration)).build()
        // 不能让后来的回调影响下一次任务。发出后没有回调也只等超时，绝不重发。
        if (!allowAction() || speech.remaining(now()) > 0 || !active() || !frame.current(service) || origin !== VoiceControlService.motionPage()) return done(false)
        val sent = service.dispatchGesture(gesture,object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) = check { done(true) }
            override fun onCancelled(gestureDescription: GestureDescription) = check { done(false) }
        },handler)
        if (!sent) return done(false)
        sentGesture = true
        service.shortcutGestureFinished()
        LabPointer.show(service,start,end,duration + 300L)
        val label = when (move.action) {
            LabVisual.Action.DRAG -> "正在拖动"
            LabVisual.Action.SWIPE -> "正在滑动"
            else -> "正在点按"
        }
        report(label)
    }
}

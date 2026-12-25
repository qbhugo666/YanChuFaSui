package com.voicecontrol.app

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executor

/** 普通对话任务只有文字入口。图片和操作均由 LabRuntime 按用户这句话重新授权。 */
internal class LabChatTask(
    private val service: VoiceControlService,
    private val text: String,
    private val history: List<LabDialogue.Turn>,
    private val worker: Executor,
    private val live: () -> Boolean,
    private val tools: LabTools.Context? = null,
    private val result: (LabModel.Answer<LabDialogue.Reply>) -> Unit
) : LabJob {
    override val speech = LabSpeechHold()
    private val handler = Handler(Looper.getMainLooper())
    private val model = LabModel.phone(service)
    private val focus = service.labFocusEpoch
    private val page = VoiceControlService.motionPage()
    @Volatile private var canceled = false

    private fun active() = !canceled && live() && VoiceControlService.labService() === service &&
        LabSettings.aiEnabled(service) && service.labFocusEpoch == focus &&
        page != null && page === VoiceControlService.motionPage()

    override fun start() {
        if (canceled) return
        handler.postDelayed({ finish(LabModel.Answer(error = "回复超时，请再试一次")) },15_000L)
        checkInput(retried = false)
    }

    private fun checkInput(retried: Boolean) {
        if (canceled) return
        if (!active()) return finish(LabModel.Answer(error = "当前环境已变化，请再说一次"))
        val check = service.labChatInput()
        if (check != LabChatInput.CLEAR) {
            Log.i("LabChat","check=" + check.name)
            if (check.recheck && !retried) {
                // 仅重读一次窗口状态，绝不重发模型请求或动作。
                handler.postDelayed({ checkInput(retried = true) },120L)
            } else finish(LabModel.Answer(error = check.message))
            return
        }
        try {
            worker.execute {
                val reply = runCatching {
                    if (!active()) return@runCatching null
                    val key = LabSettings.aiKey(service,model.profile) ?: return@runCatching LabModel.Answer<LabDialogue.Reply>(error = "请检查 AI 密钥")
                    val second = service.labChatInput()
                    if (second != LabChatInput.CLEAR) {
                        Log.i("LabChat","beforeRequest=" + second.name)
                        return@runCatching LabModel.Answer<LabDialogue.Reply>(error = second.message)
                    }
                    if (!active()) return@runCatching null
                    val response = model.converse(key,text,history,null,tools,::active)
                    Log.i("LabChat",if (response.plan != null) "reply=received" else "reply=unavailable")
                    response
                }.getOrNull()
                handler.post { deliver(reply ?: LabModel.Answer(error = "暂时没能回复，请再试一次")) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            finish(LabModel.Answer(error = "助手暂时忙，请再试一次"))
        }
    }

    private fun deliver(answer: LabModel.Answer<LabDialogue.Reply>) {
        if (canceled) return
        if (!active()) return finish(LabModel.Answer(error = "当前环境已变化，请再说一次"))
        val wait = speech.remaining(SystemClock.elapsedRealtime())
        if (wait > 0 && answer.plan !is LabDialogue.Reply.Say) {
            handler.postDelayed({ deliver(answer) },wait)
        } else finish(answer)
    }

    private fun finish(answer: LabModel.Answer<LabDialogue.Reply>) {
        if (canceled) return
        cancel()
        result(answer)
    }

    override fun cancel() {
        canceled = true
        handler.removeCallbacksAndMessages(null)
        model.cancel()
    }
}

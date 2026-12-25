package com.voicecontrol.app

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executor

/** 只回答一次明确的看屏问题。只取原窗口的一帧，没有手势、导航或再次请求的入口。 */
internal class LabScreenAnswer(
    private val service: VoiceControlService,
    private val goal: String,
    private val bound: Pair<String, Int>,
    private val worker: Executor,
    private val live: () -> Boolean,
    private val result: (String) -> Unit,
    private val history: List<LabDialogue.Turn> = emptyList()
) : LabJob {
    companion object {
        private const val TIMEOUT = 12_000L
        private const val CHANGED = "画面已切换，已停止看屏"
        private const val UNAVAILABLE = "没有收到有效的看图回答"
        private val question = Regex(
            "(?:请问|请告诉我|告诉我|帮我看看|请)?[，,]?(?:现在|目前|当前)?" +
                "(?:这(?:里|个)?是什么(?:页面|界面|画面|游戏|应用|软件|意思)?|" +
                "(?:这(?:个|张)?|本)?(?:界面|页面|画面|屏幕|图)(?:上|里)?(?:有什么(?:内容|功能|东西)?|显示(?:了|的|着)?什么|是什么)|" +
                "(?:你)?(?:看到|看见)了?什么|" +
                "(?:这一步|这步|下一步|接下来)(?:应该|该|要)?(?:怎么|如何)(?:做|操作|走)|" +
                "(?:这(?:个|款)?游戏|这(?:一)?关)(?:应该|该|要)?(?:怎么|如何)(?:玩|过))" +
                "(?:呢|啊|呀|吗)?"
        )

        // 对任意当前画面都能提问，不需要预先列举每种应用、游戏或控件的名称。
        private val explain = Regex(
            "^(?:请|帮我|请帮我)?(?:解释|说明|介绍|分析|描述|总结)(?:一下|下)?(?:这|当前|画面|屏幕|上面|下面|左边|右边).+" +
                "|^(?:请问|告诉我)?(?:为什么|为啥).+" +
                "|.+(?:什么意思|是什么含义|有何区别|有什么区别|有什么不同|有什么用|是干什么的|代表什么|什么原因|怎么回事)[呢啊呀吗]?$"
        )
        private val action = Regex("点击|点开|点一下|帮我点|选择|打开|执行|拖动|拖到|滑动|按住|长按|输入|跳转|关闭|然后|接着|再去|实时操作|看屏幕")

        // 接受去掉「看屏幕」的整句。问位置、手势和实时任务继续由各自的流程处理。
        fun matches(goal: String): Boolean {
            if (goal.length !in 2..88 || goal.any { it.isISOControl() }) return false
            val text = LabPolicy.clean(goal).replace(" ", "")
            return (question.matches(text) || explain.matches(text) && !action.containsMatchIn(text)) &&
                LabPolicy.canAsk(text) && !LabViewFrame.privateValue(text)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val model = LabModel.phone(service)
    private val origin = VoiceControlService.motionPage()
    private val focus = service.labFocusEpoch
    private val startedAt = SystemClock.elapsedRealtime()
    private var started = false
    private var requested = false
    @Volatile var answered = false
        private set
    @Volatile private var canceled = false
    override val speech = LabSpeechHold()

    private fun active() = !canceled && origin != null &&
        origin === VoiceControlService.motionPage() && focus == service.labFocusEpoch &&
        VoiceControlService.labService() === service && SystemClock.elapsedRealtime() - startedAt < TIMEOUT &&
        live() && LabSettings.screenEnabled(service)

    private fun accepts(frame: LabViewFrame) = active() && frame.owner == bound.first &&
        frame.windowId == bound.second && frame.current(service)

    override fun start() {
        if (started || canceled) return
        started = true
        try {
            if (!LabDialogue.safeText(goal)) return finish("问题中含有敏感信息，未发送")
            if (!active() || LabViewFrame.activeWindow(service,readOnly = true) != bound) {
                finish(CHANGED)
                return
            }
            handler.postDelayed({ finish("看屏超时，请再试一次") }, TIMEOUT)
            LabViewFrame.capture(service, worker, ::active, lowLatency = LabConversation.quickLook(goal),
                readOnly = true, failed = ::finish) { frame ->
                if (requested || canceled) return@capture
                requested = true
                if (frame == null) finish("窗口已变化，未发图")
                else if (!accepts(frame)) finish(CHANGED)
                else ask(frame)
            }
        } catch (_: Exception) {
            finish("系统截屏失败，未发图")
        }
    }

    private fun ask(frame: LabViewFrame) {
        try {
            worker.execute {
                val message = runCatching {
                    if (!accepts(frame)) return@runCatching CHANGED
                    val key = LabSettings.aiKey(service,model.profile) ?: return@runCatching "请检查 AI 密钥"
                    val reply = model.converse(key,goal,history,frame.jpeg) { accepts(frame) }
                    (reply.plan as? LabDialogue.Reply.Say)?.text?.also { answered = true } ?: reply.error ?: UNAVAILABLE
                }.getOrDefault(UNAVAILABLE)
                handler.post {
                    if (!canceled) finish(if (accepts(frame)) message else CHANGED)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            finish(UNAVAILABLE)
        }
    }

    private fun finish(message: String) {
        if (canceled) return
        cancel()
        result(message)
    }

    override fun cancel() {
        if (canceled) return
        canceled = true
        handler.removeCallbacksAndMessages(null)
        model.cancel()
    }
}

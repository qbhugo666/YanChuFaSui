package com.voicecontrol.app

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock

/** 音频只交给识别服务。动作、输入和编辑仍由本机原有入口处理。 */
internal object LabTranscript {
    fun immediate(local: String, dictating: Boolean): Boolean {
        val text = local.replace(" ", "")
        return "退出" in text || (!dictating && (text == "继续" || LabPolicy.stop(text)))
    }

    fun choose(local: String, remote: String?, dictating: Boolean): String {
        if (immediate(local, dictating) || remote == null) return local
        val text = if (dictating) remote.trim() else LabPolicy.clean(remote)
        if (text.isBlank() || text.length > 512 || text.any { it.isISOControl() }) return local
        if (!dictating) {
            val heard = local.replace(" ", "")
            if (heard.startsWith("别") || heard.startsWith("不") || heard.startsWith("取消")) return local
            if (SpeechFiller.onlyFillers(text)) return ""
        }
        return text
    }
}

/** 只给新连接补齐本句起音。不会把这段音频重新喂给本地识别器。 */
internal class LabSpeechHead(private val capacity: Int = 8000) {
    private val data = ShortArray(capacity)
    private var count = 0
    private var next = 0
    fun append(input: ShortArray, size: Int) {
        require(size in 0..minOf(input.size, capacity))
        val first = minOf(size, capacity - next)
        input.copyInto(data, next, 0, first)
        if (first < size) input.copyInto(data, 0, first, size)
        count = minOf(count + size, capacity)
        next = (next + size) % capacity
    }
    fun take(): ShortArray {
        val out = ShortArray(count)
        val start = if (count < capacity) 0 else next
        val first = minOf(count, capacity - start)
        data.copyInto(out, 0, start, start + first)
        if (first < count) data.copyInto(out, first, 0, count - first)
        clear()
        return out
    }
    fun clear() {
        if (count > 0) data.fill(0)
        next = 0
        count = 0
    }
}

/** 一句最多交付一次。允许网络失败早于本地断句，也允许超时后才到达最终结果。 */
internal class LabSpeechResult {
    private var answered = false
    private var answer: String? = null
    private var receiver: ((String?) -> Unit)? = null
    var closed = false
        private set
    fun reply(text: String?) {
        if (closed || answered) return
        answered = true
        answer = text
        deliver()
    }
    fun listen(callback: (String?) -> Unit) {
        if (closed || receiver != null) return
        receiver = callback
        deliver()
    }
    // 下一句开始时若仍没有结果，沿用本机已听到的整句，之后不再采纳迟到的答复。
    fun settle() = reply(null)
    fun close() {
        closed = true
        receiver = null
        answer = null
    }
    private fun deliver() {
        val callback = receiver ?: return
        if (!answered) return
        val result = answer
        close()
        callback(result)
    }
}

/** 每个录音循环只建一个，只有人声出现才建连接。网络和密钥工作不占用录音线程。 */
internal class LabAutoSpeech(
    private val context: Context,
    private val ready: (Any) -> Boolean,
    private val mode: () -> String,
    private val dictationUntil: () -> Long
) {
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val lock = context.getSystemService(KeyguardManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private var revision = -1L
    private var enabled = false
    private var head: LabSpeechHead? = null
    private var current: Turn? = null
    private var lastPage: Any? = null
    private var lastFocus = -1L
    private var lastAssistant = -1L
    private var lastMode = ""
    private var lastSource: Any? = null
    private var blocked = false
    @Volatile private var ended = false
    @Volatile private var retryAfter = 0L
    private var pending: Turn? = null // 仅主线程
    private var available = false
    private var checkAt = 0L

    private fun safeEnvironment() = runCatching {
        power.isInteractive && !lock.isKeyguardLocked && audio.mode == AudioManager.MODE_NORMAL
    }.getOrDefault(false)

    fun listening(): Boolean {
        val epoch = LabSettings.speechRevision
        if (epoch != revision) {
            revision = epoch
            enabled = runCatching { LabSettings.speechEnabled(context) }.getOrDefault(false)
            reset()
            lastSource = null
            retryAfter = 0L
        }
        return enabled && !ended
    }

    fun frame(source: Any, pcm: ShortArray, n: Int, speaking: Boolean, segment: Boolean) {
        val page = VoiceControlService.motionPage()
        val service = VoiceControlService.labService()
        val focus = service?.labFocusEpoch ?: -1L
        val state = mode()
        val now = SystemClock.elapsedRealtime()
        val assistant = LabAssistantSession.revision
        val changed = lastPage !== page || lastMode != state || lastSource !== source || lastFocus != focus ||
            lastAssistant != assistant
        lastAssistant = assistant
        lastPage = page
        lastFocus = focus
        lastMode = state
        lastSource = source
        if (changed || now >= checkAt || current == null && (speaking || segment)) {
            available = safeEnvironment()
            checkAt = now + 200L
        }
        if (changed || !available || service == null || page == null || !ready(source) || now < retryAfter) {
            reset()
            blocked = speaking || segment
            return
        }
        if (blocked) {
            if (!speaking && !segment) blocked = false
            return
        }
        val active = current
        if (active != null) {
            active.stream.offer(pcm, n)
            // 检测器晚于真正起音。保留收尾期未判成人声的片段，接话时也能听到开头。
            if (speaking || segment) head?.clear() else head?.append(pcm,n)
            return
        }
        val lead = head ?: LabSpeechHead().also { head = it }
        lead.append(pcm, n)
        if (!speaking && !segment) return
        val turn = Turn(service, source, page, state, revision, focus, assistant)
        current = turn
        val first = lead.take()
        try { turn.stream.offer(first, first.size) } finally { first.fill(0) }
        main.post {
            pending?.settle()
            turn.start()
        }
    }

    val active get() = current != null

    /** 只由录音线程调用。本地分段即使没认出字也要收尾。 */
    fun accept(local: String, dispatch: (String, VoiceControlService.LabEditor?) -> Unit) {
        val turn = current ?: return
        if (LabTranscript.immediate(local, turn.dictating)) {
            reset()
            main.post {
                pending?.cancel()
                if (!ended) dispatch(local, null)
            }
            return
        }
        turn.endpoint.accept()
        turn.local.append(local)
        turn.dispatch = dispatch
    }

    fun tick(n: Int, speaking: Boolean) {
        val turn = current ?: return
        when (turn.endpoint.frame(n, speaking)) {
            LabEndpoint.Event.END -> {
                current = null
                turn.stream.finish()
                main.post { turn.await() }
            }
            LabEndpoint.Event.DISCARD, LabEndpoint.Event.INTERRUPT -> reset()
            LabEndpoint.Event.LISTEN -> Unit
        }
    }

    private fun reset() {
        current?.cancel()
        current = null
        head?.clear()
    }

    fun close() {
        ended = true
        reset()
        main.post { pending?.cancel() }
    }

    private inner class Turn(
        val service: VoiceControlService, val source: Any, val page: Any, val state: String, val epoch: Long,
        val focus: Long, val assistant: Long
    ) {
        val dictating = state == "dictation"
        val endpoint = LabEndpoint(dictating)
        val local = StringBuilder()
        var dispatch: ((String, VoiceControlService.LabEditor?) -> Unit)? = null
        @Volatile private var cancelled = false
        @Volatile private var editor: VoiceControlService.LabEditor? = null
        private val result = LabSpeechResult()
        private val deadline = Runnable { result.reply(null) }
        private var failure: String? = null
        private var interrupted = false
        val stream = LabSpeech("", { word -> main.post { result.reply(word) } },
            { reason -> main.post { if (!result.closed) { failure = reason; result.reply(null) } } },
            ::allowed)

        private fun valid() = !cancelled && !ended && epoch == LabSettings.speechRevision &&
            ready(source) && state == mode() && assistant == LabAssistantSession.revision &&
            service === VoiceControlService.labService() &&
            focus == service.labFocusEpoch && page === VoiceControlService.motionPage() && safeEnvironment()

        // LabSpeech 在取密钥前就会做第一次检查。只在网络线程取焦点，后续帧不可改绑。
        private fun allowed(): Boolean {
            if (!valid() || !service.labSpeechAllowed()) return false
            if (dictating) {
                val bound = editor
                if (bound == null) {
                    val target = service.labEditor() ?: return false
                    editor = target
                    if (cancelled) { target.close(); return false }
                } else if (!service.labStillFocused(bound)) return false
            }
            return valid()
        }

        fun start() {
            if (cancelled || ended) return
            stream.start { if (valid()) LabSettings.speechKey(context) else null }
        }

        fun settle() {
            interrupted = true
            result.settle()
        }

        fun await() {
            if (!valid()) { cancel(); return }
            pending?.settle()
            pending = this
            val wait = if (dictating) minOf(3000L,dictationUntil() - SystemClock.elapsedRealtime() - 150L) else 1250L
            if (wait > 0L) main.postDelayed(deadline, wait) else settle()
            result.listen { remote ->
                try {
                    if (!valid()) return@listen
                    val target = editor
                    if (target != null && !service.labStillFocused(target)) return@listen
                    if (remote == null && !interrupted && failure != "没有听清，请再说一次" &&
                        failure != "云端识别已停止" && failure != "这句话太长，请分开说") {
                        retryAfter = SystemClock.elapsedRealtime() + 5000
                        val reason = failure?.takeIf { it.startsWith("请检查") } ?: "云端暂不可用"
                        VoiceControlService.updateBar("$reason\n已改用本机识别")
                    }
                    val text = LabTranscript.choose(local.toString(),remote,dictating)
                    if (text.isNotBlank() && valid()) dispatch?.invoke(text, target)
                } finally { cancel() }
            }
        }

        fun cancel() {
            cancelled = true
            stream.cancel()
            editor?.close()
            if (Looper.myLooper() == Looper.getMainLooper()) retire() else main.post { retire() }
        }
        private fun retire() {
            result.close()
            main.removeCallbacks(deadline)
            if (pending === this) pending = null
        }
    }
}

package com.voicecontrol.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentProviderClient
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlin.concurrent.thread
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 前台服务：会话期间占用麦克风，做【离线】语音识别。
 *
 * 安全设计（本项目最高优先级约束，不可妥协）：
 *  1. 识别出「退出」 → 立刻释放麦克风并停止；
 *  2. [SessionTiming] 每轮最多 25 分钟，到点前 20 秒预警。调试版可在最终预警期主动重开一轮。
 *     预警期说「继续」续期（仅预警期有效），不续期到点释放（2026-09-14 用户拍板
 *     删除静音自动释放——60s 安静就断太激进，交给看门狗时间制即可）；
 *  3. 锁屏立即释放，保证紧急通道随叫随到。
 */
private object NativeModelInitLock { val lock = Any() }

class VoiceService : Service() {

    companion object {
        private const val TAG = "VoiceControl"
        private const val AUDIO_DECISION_INIT_TIMEOUT_MS = 10_000L
        private const val AUDIO_DECISION_RETRY_BACKOFF_MS = 60_000L
        private val AUDIO_DECISION_CONNECT_LOCK = Any()
        @Volatile private var audioDecisionBlockedUntil = 0L
        const val CHANNEL_ID = "voice_session"
        const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "com.voicecontrol.app.action.STOP"
        // 主页状态卡「已完成」停留时长：给足视觉确认，再自动回聆听态
        // 测试注入（开发期专用）：不经过麦克风，直接重放「识别→匹配→执行」全链路
        const val ACTION_SIMULATE = "com.voicecontrol.app.action.SIMULATE"
        const val EXTRA_TEXT = "com.voicecontrol.app.extra.TEXT"

        // 飞行记录仪（v0.51.0）：会话出生在偏好里留档、正常结束销档——
        // 下次启动若档还在 = 上次会话没落地（进程被杀/崩溃，当时无法记录），事后追认
        private const val KEY_SESSION_ACTIVE_SINCE = "session_active_since"

        // 自定义说法录入（v0.39.0）：绑定页请求捕获下一句识别原文——复用正常会话链路
        // （前台服务/看门狗/静音释放全在），听到第一句自动还麦。绑定页轮询 lastCaptured 取结果
        @Volatile
        var captureArmed: Boolean = false
        @Volatile
        var lastCaptured: String? = null

        // 听写武装标志（v0.40.0）：companion 存储——单发注入会 stopSelf 重启服务实例，
        // 实例字段会在两条注入之间丢状态（2026-09-12 实测踩坑）；截止时间=elapsedRealtime 毫秒
        @Volatile
        var dictationArmed: Boolean = false
        @Volatile
        var dictationDeadline: Long = 0L

        // 回声测试台（开发期专用）：用 USAGE_MEDIA 外放 assets/echo_cmd.wav
        // ——与抖音/视频 App 完全同一条音频通道，1:1 复刻「外放声音被麦克风拾取」场景。
        // 用途：修复前复现 bug（基线）、修复后验证回声是否真被消除。
        // v0.56.26：Release 构建由 DEBUG 门禁自动禁用，无需删码。
        //
        // 安全约束（2026-09-08 深夜噪音事故后强制）：绝不循环播放，播完自动停；
        // 并设硬性超时上限，即使 STOP 命令丢失也必定自动停，不可能无限念。
        const val ACTION_ECHO_TEST = "com.voicecontrol.app.action.ECHO_TEST"
        const val ACTION_ECHO_STOP = "com.voicecontrol.app.action.ECHO_STOP"
        private const val ECHO_TEST_FILE = "echo_cmd.wav"
        // 外放硬性超时上限（毫秒）：到点强制停，绝不依赖外部 STOP 命令
        private const val ECHO_TEST_MAX_MS = 12_000L

        // 离线 ASR 测试台（开发期专用，Release 由 DEBUG 门禁自动禁用）：把 assets 里的 wav 直接喂给识别器，
        // 不经过麦克风、不发出任何声音——用于静音诊断「点击十八→点击八」这类丢字问题。
        // 自建临时 recognizer/vad 实例（不复用会话中的），避开与识别线程的 native 并发。
        // 可传 EXTRA_SCORE 对比不同热词权重的准确率，一个 build 内完成 A/B。
        const val ACTION_ASR_TEST = "com.voicecontrol.app.action.ASR_TEST"
        const val EXTRA_WAV = "com.voicecontrol.app.extra.WAV"
        const val EXTRA_SCORE = "com.voicecontrol.app.extra.SCORE"

        // 输入框文本操作探针（开发期诊断，Release 由 DEBUG 门禁自动禁用）
        const val ACTION_TEXT_PROBE = "com.voicecontrol.app.action.TEXT_PROBE"
        const val ACTION_DECISION_PROBE = "com.voicecontrol.app.action.DECISION_PROBE"
        // M6 固定 PCM 一致性探针（2026-09-30 D 复核①）：只推理不派发动作——读 PC 基准
        // probe_fixed.json 中的 wav，跑与生产完全相同的 decideDetailed 链（真实 encoder
        // pooled→双头），结果写 files/m6_android_probe.json 供 PC compare。
        const val ACTION_M6_PCM_PROBE = "com.voicecontrol.app.action.M6_PCM_PROBE"

        // 崩溃触发后门（开发期诊断，Release 由 DEBUG 门禁自动禁用）
        const val ACTION_CRASH_TEST = "com.voicecontrol.app.action.CRASH_TEST"

        // 热词权重（contextual biasing）。保持 8.0：2026-09-08 曾用离线 ASR 测试台做 8.0 vs 2.0 A/B，
        // 两者对「点击十八/十三/二十五」识别结果完全一致——「权重过高导致丢字」假设被证伪，
        // 无证据不改；8.0 是实测能改善「抖婴→抖音」这类听岔的值。
        private const val HOTWORDS_SCORE = 8.0f

        const val SAMPLE_RATE = 16000

        // 静音自动释放已于 2026-09-14 用户拍板删除：会话时长完全由看门狗时间制管理

        // 退出命令词
        private const val CMD_EXIT = "退出"

        // 延期命令词（看门狗预警时说「继续」延长占用时长）
        private const val CMD_CONTINUE = "继续"

        // 纯语气词：ASR 常把口癖/残音识别成这些（如「返回」被听成「喂」）。
        // 商用体验原则（2026-09-08 用户定）：没识别对就保持安静继续聆听，不把误识别展示给用户。
        // 「点击」（2026-09-22 用户拍板加入）：说话慢被 VAD 断句截出的「点击」二字会被拼音模糊
        // 兜到「单击」(dian/dan 近音) 误触轻点——整句恰好「点击」时静默忽略；
        // 带宾语的「点击X」整句不同，不受影响，照常走文字点击
        private val NOISE_WORDS = setOf(
            "喂", "喂喂", "嗯", "嗯嗯", "呃", "啊", "啊啊", "哦", "噢",
            "哎", "唉", "呀", "哈", "哈哈", "嘿", "诶", "欸", "点击"
        )

        // 命令冷却：同一动作执行后多久内不重复执行（防误触发连击）。
        // v0.55.4 从 1.5s 压到 0.8s：2026-09-16 用户拍板（连发同命令翻页更快）；
        // 1.5s 是抖音外放事故定的铁闸，压短后外放误触发可能多执行几次——熔断（8s 6 次）仍在兜底。
        // 回退条件：外放场景误触发变多改回 1500L
        private const val COOLDOWN_MS = 800L

        // 带附加提示的动作（执行器会写 actionNote，识别层优先展示提示而非通用文案）
        private val reviewedEdits = setOf("text_delete", "text_clear")
        private val NOTE_ACTIONS = setOf(
            "volume_up", "volume_down", "volume_mute",
            "nudge_up", "nudge_down", "nudge_left", "nudge_right",
            "zoom_in", "zoom_out",
            "text_cursor_left", "text_cursor_right", "text_delete", "text_clear",
            "take_screenshot",
        )

        // 熔断：时间窗与阈值——窗口内执行次数过多即判定误循环，释放麦克风
        private const val CIRCUIT_WINDOW_MS = 8000L
        private const val CIRCUIT_MAX_EXEC = 6

        // 重复执行：最大次数（超过拒绝，防止失控/崩溃）
        private const val MAX_REPEAT = 10

        // 重复执行：两次动作之间的间隔（滑动拖动 550ms + 缓冲，避免打断上一段拖动手势）
        private const val REPEAT_INTERVAL_MS = 620L

        // 长按待命模式：进入后多久没收到数字/「中间」就自动退出
        private const val LONG_PRESS_MODE_TIMEOUT_MS = 5000L

        // 数字词热词（十一～九十九）：2026-09-08 真人实测发现「点击十八→点击二十/点击八」丢字。
        // 实测规律：单独念的完整数字词（如「十六」）识别极稳，动词+数字粘连时丢「十」——
        // 把全部两位数整词加入热词表，让解码时倾向输出完整数字词，不做两步式（保留一步直给的快）。
        private val NUMBER_HOTWORDS = buildList {
            val digits = listOf("零", "一", "二", "三", "四", "五", "六", "七", "八", "九")
            add("十")
            for (n in 11..99) {
                if (n % 10 == 0) continue // 整十数口语不常用，减词表体积
                add(digits[n / 10] + "十" + digits[n % 10])
            }
        }

        // 重复家族热词（v0.53.1）：此前整个家族缺席——解码器无偏置时偏爱常见搭配，
        // 用户实测「重复五次/六次」被听成「重复一次」、「重复一次」本身也时灵时不灵。
        // 「一次」~「十次」「两次」与「重复 ×」一并覆盖，「再来一次」为口语变体
        private val REPEAT_HOTWORDS = buildList {
            val ci = listOf("一次", "两次", "三次", "四次", "五次", "六次", "七次", "八次", "九次", "十次")
            ci.forEach { add(it); add("重复$it") }
            add("再来一次")
        }
    }

    @Volatile private var audioRecord: AudioRecord? = null
    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    @Volatile private var micProfile = CallMicrophone.DAILY
    @Volatile private var callMicSilenced: Boolean? = null
    private val capturePolicy = SharedCapturePolicy()
    private var recorderChanges: AudioManager.AudioRecordingCallback? = null
    private var recordingChanges: AudioManager.AudioRecordingCallback? = null
    private var removeModeListener: (() -> Unit)? = null
    private var callEndDelay = CallEndDelay()
    private val checkMicMode = Runnable { refreshMicrophoneMode() }
    private var recognizer: OfflineRecognizer? = null
    private var vad: Vad? = null

    // 音频前处理效果器（回声消除/降噪/自动增益）：挂在 AudioRecord 的会话上，释放麦克风时一并释放
    private var aecEffect: AcousticEchoCanceler? = null
    private var nsEffect: NoiseSuppressor? = null
    private var agcEffect: AutomaticGainControl? = null

    @Volatile
    private var recording = false

    private var recordThread: Thread? = null
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var lab: LabRuntime? = null

    private fun stopLab() {
        lab?.cancel()
        lab = null
    }

    private fun assistantRuntime(): LabRuntime {
        val generation = sessionGeneration
        return lab ?: LabRuntime(this,
            ready = { isSessionCurrent(generation) && recording && micProfile == CallMicrophone.DAILY &&
                callMicSilenced != true && !captureArmed && VoiceControlService.isReady() &&
                sessionTiming?.let { SystemClock.elapsedRealtime() < it.hardDeadlineMs } == true &&
                VoiceControlService.shortcuts?.demonstrating != true },
            ordinary = { ordinaryMicrophone() },
            allowAction = { shortcutDelay() == 0L && allowCircuitAction("lab_navigation") },
            actionDelay = ::shortcutDelay,
            perform = ::performAssistantAction,
            extend = { if (isSessionCurrent(generation) && recording) handleExtendSession() }
        ).also { lab = it }
    }

    private fun prepareAssistant(keepRepeat: Boolean = false) {
        VoiceControlService.shortcuts?.takeIf { it.playing }?.stop()
        VoiceControlService.cancelSwipeCheck()
        noteUserActionDispatched()
        if (!keepRepeat) lastAction = null
    }

    private fun enterFromSettings() {
        if (!LabAssistantSession.consumeRequest() || !recording || stopRequested || stopExpiredSession()) return
        if (assistantRuntime().enter()) {
            prepareAssistant()
            restoreBarStatus.run()
        }
    }

    /** 只接真实普通聆听。网格中的数字、缩放和点按沿用原有本地逻辑。 */
    private fun labCommand(text: String, heardPage: Any?, heardFocus: Long?, local: (String) -> Unit): Boolean {
        val runtime = lab
        val explicit = LabPolicy.request(text)
        if (explicit == null && runtime?.entered != true) return false
        if (runtime?.entered == true && LabPolicy.leaveAssistant(text)) {
            runtime.leave()
            return true
        }
        if (text.contains(CMD_EXIT)) { stopLab(); return false }
        if (!ordinaryMicrophone() || VoiceControlService.isGridShowing() && explicit == null ||
            VoiceControlService.shortcuts?.demonstrating == true) return false
        val word = LabPolicy.clean(text)
        val literal = currentMatcher().literal(word)
        if (explicit == null && literal == null &&
            (word in NOISE_WORDS || SpeechFiller.onlyFillers(word))) return true
        if (literal != null && currentMatcher().isCustomMatch(literal)) {
            runtime?.yieldToLocal()
            return false
        }
        if (!LabSettings.aiEnabled(this)) {
            if (explicit != null && LabSettings.needsConsent(this,LabSettings.Service.AI)) {
                VoiceControlService.assistantMessage("请在实验室开启「AI 操作」")
                return true
            }
            return false
        }
        val ordinaryCommand = explicit == null && (literal != null || LabConversation.localCommand(word))
        val request = explicit ?: if (!ordinaryCommand && runtime?.waitingForGoal == false)
            LabPolicy.followUp(text) else null
        val direct = LabConversation.direct(text) { currentMatcher().literal(it) != null }
        if (!ordinaryCommand && direct == null && !LabPolicy.stop(word) && !LabConversation.progressQuery(word))
            prepareAssistant(keepRepeat = word.contains("重复") || word.contains("再来") ||
                word.contains("再做") || word.contains("再执行") || word == "确认执行" || word == "确定执行")
        return assistantRuntime().heard(text,request,heardPage,ordinaryCommand,heardFocus,direct,local)
    }

    // 命令冷却：记录每个动作最后一次执行时间（elapsedRealtime 毫秒）
    private val lastExecTime = mutableMapOf<String, Long>()

    // 熔断：记录最近若干次执行时间，窗口内次数过多则熔断
    private val execHistory = ArrayDeque<Long>()

    // 临时结果的显示期限由胶囊统一管理。到期时读取当前状态，不恢复上一次的旧文案。
    private val restoreBarStatus = Runnable {
        if (!recording || stopRequested || stopExpiredSession()) return@Runnable
        SessionState.phase = SessionState.Phase.LISTENING
        val timing = sessionTiming
        when {
            timing != null && timing.inReminderWindow(SystemClock.elapsedRealtime()) -> showReminder(timing)
            callMicSilenced == true -> VoiceControlService.warnBar("收音已暂停", persistent = true)
            longPressMode -> VoiceControlService.setBarStatus("长按模式")
            dictationMode -> VoiceControlService.setBarStatus("听写中")
            lab?.entered == true -> VoiceControlService.setBarStatus("小助手")
            else -> VoiceControlService.setBarStatus(null)
        }
    }

    /** 提醒只负责显示，截止时间由 SessionTiming 控制。 */
    private fun showReminder(timing: SessionTiming) {
        val prompt = when {
            dictationMode -> "聆听即将结束\n当前为听写模式"
            longPressMode -> "聆听即将结束\n当前为长按模式"
            else -> timing.reminder(BuildConfig.DEBUG)
        }
        VoiceControlService.warnBar(prompt, persistent = true)
    }

    // 命令匹配层（v0.4：识别结果 → 词表纠错）。v0.39.0 起带用户自定义说法（语音绑定）：
    // 按绑定文件时间戳缓存重建——绑定保存后下一次识别即生效，无需重启会话/进程
    private var cachedMatcher: CommandMatcher? = null
    private var matcherStamp = Long.MIN_VALUE

    private val dictationTerms by lazy {
        runCatching {
            assets.open("dictation_terms.tsv").bufferedReader(Charsets.UTF_8).useLines(DictationTerms::fromLines)
        }.onFailure { Log.w(TAG, "听写补充词库无法读取，使用原听写流程", it) }.getOrNull()
    }

    private fun currentMatcher(): CommandMatcher {
        val stamp = CustomBindings.stamp(applicationContext)
        cachedMatcher?.let { if (stamp == matcherStamp) return it }
        val json = assets.open("commands.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val bindings = CustomBindings.all(applicationContext).map { it.phrase to it.action }
        val built = CommandMatcher.fromJson(json, bindings)
        Log.i(TAG, "匹配器已构建：标准词表 + 自定义说法 ${bindings.size} 条")
        cachedMatcher = built
        matcherStamp = stamp
        return built
    }

    // 上一次动作（供「重复」命令回放）
    private sealed class LastAction {
        data class Command(val action: String, val focusedEditOnly: Boolean = false) : LastAction()
        data class MoveCursor(val characters: Int) : LastAction()
        data class Slider(val replay: SliderControl.Replay) : LastAction()
        data class TapLabel(val number: Int) : LastAction()
        data class TapPoint(val x: Float, val y: Float) : LastAction()
        /** v0.57.19：网格长按落点（「重复」回放同点位长按） */
        data class LongPressPoint(val x: Float, val y: Float) : LastAction()
    }
    private var lastAction: LastAction? = null
    @Volatile private var recentMotion: MotionRepeat? = null

    private fun rememberMotion(action: String) {
        recentMotion = MotionRepeat.after(action, SystemClock.elapsedRealtime(), VoiceControlService.motionPage())
    }
    // 重复任务句柄已升级为 RepeatRun（uid+times+executed，2026-09-30）——声明移至 repeatLastAction 旁

    // 长按待命模式（两步式：先「长按」进入，再报数字/「中间」，提升「动词+数字」识别率）
    @Volatile private var longPressMode = false
    private val longPressModeRunnable = Runnable {
        exitLongPressMode()
        restoreBarStatus.run()
    }

    // 听写模式（v0.40.0，小米式一次性短听写，用户拍板）：说「输入/听写」立即进入，
    // 下一句识别原文直接写入输入框，说完停顿（VAD 分句）即结束——不做「退出听写」往返。
    // 武装标志存 companion（服务实例可能在两条注入间被 stopSelf 重启）；实例 runnable 只负责到点恢复横条文案
    private var keyboardTarget: VoiceControlService.KeyboardEditor? = null
    private var dictationMode
        get() = dictationArmed && SystemClock.elapsedRealtime() < dictationDeadline
        set(value) {
            dictationArmed = value
            if (value) VoiceControlService.cancelPendingLabelRefresh()
            if (value) dictationDeadline = SystemClock.elapsedRealtime() + 12_000L
        }
    private val dictationTimeoutRunnable = Runnable {
        if (!dictationMode) {
            keyboardTarget = null
            restoreBarStatus.run()
            UsageLog.appendEvent("→ 听写超时")
        }
    }
    // 最近一次听写落笔时刻（v0.56.25）：「删除」→「输入」近音纠偏的时间窗基准
    private var lastInsertAt = 0L
    // v0.56.27：5 秒纠偏已移除（重复输入场景误伤，用户拍板）——字段保留待后续数据方案复用

    /** 未命中识别原文持久落盘（v0.56.26）：files/asr_misses.json 环形 200 条——
     *  积累真实听岔样本，按用户口音做数据驱动的定向纠错表 */
    private fun persistMiss(text: String) {
        try {
            val f = java.io.File(applicationContext.filesDir, "asr_misses.json")
            val arr = if (f.exists()) org.json.JSONArray(f.readText()) else org.json.JSONArray()
            arr.put(org.json.JSONObject().put("t", System.currentTimeMillis()).put("text", text))
            while (arr.length() > 200) arr.remove(0)
            f.writeText(arr.toString())
        } catch (_: Exception) {
            // 样本落盘失败不影响主流程
        }
    }

    // 「重复」回放（v0.39.1 治本）：不再维护白名单——任何派发成功的动作都记入 lastAction，
    // 「重复一次/N 次」回放的就是上一个动作本身，新增功能天然可重复、无需登记。
    // 历史教训：v0.4 白名单早于 v0.17 设备控制组，音量动作从未登记 →「增加音量后重复一次」失效。
    // 安全边界：exit 走红线不经派发（双保险见 dispatchCommand）；重复上限 10 次；音量受 80% 帽约束

    // 每轮只排一次硬截止。「继续」只换分段回调，调试版「重置」开始新一轮。
    private val hardStopRunnable = Runnable { stopExpiredSession() }
    private val watchdogRunnable = Runnable { stopExpiredSession() }
    // 静音自动释放 runnable 已删（2026-09-14 用户拍板）：安静不再提前断会话，看门狗时间制独挑大梁
    // 锁屏自动释放：黑屏（SCREEN_OFF）立即还麦，保证锁屏状态下随时能唤起小爱
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                Log.i(TAG, "锁屏，自动释放麦克风")
                releaseAndStop("锁屏自动释放")
            }
        }
    }
    private val warnRunnable = Runnable {
        val timing = sessionTiming ?: return@Runnable
        if (!stopExpiredSession() && timing.inReminderWindow(SystemClock.elapsedRealtime())) {
            Log.i(TAG, "WARN_SHOWN 会话提醒已显示")
            showReminder(timing)
        }
    }

    // 30 秒滚动窗口内的"近似退出被拦"时间戳（守卫升级阶梯用，见 dispatchMatched）
    private val fuzzyExitRejects = ExitAttempts()

    // 只在录音提交成功时创建；开发注入与未完成的初始化没有会话时间表。
    @Volatile
    private var sessionTiming: SessionTiming? = null

    // 停止请求：释放后置 true，后台初始化线程逐阶段检查，防止「停止后初始化完成又抢麦」的竞态
    @Volatile
    private var stopRequested = false

    // 会话代际：每次启动新会话 +1，初始化线程捕获自己的代际，阶段间核对待办——
    // 加载期间被「退出再重开」顶替时，旧线程就地释放已分配资源，防双初始化 / native 内存泄漏
    @Volatile
    private var sessionGeneration = 0

    // 句子身份（2026-09-28 M4）：sessionTag 在会话提交点生成、utteranceSeq 由识别线程单调递增，
    // 组成 utteranceId 贯穿 采集→判定→使用记录——记录关联不再靠「识别文本相同」匹配
    // （旧法在「同一句连说两遍」时会关联错条目），跨句永不串号。
    // @Volatile（2026-09-30 收尾轮）：重复任务的迟到判定在主线程读、识别线程写。
    @Volatile
    private var sessionTag = ""
    @Volatile
    private var utteranceSeq = 0

    // 启动加载在途标记（v0.55.7）：true = 有初始化线程正在加载模型且尚未落地/夭折。
    // 在途期间的重复启动请求一律忽略——此前每次点击都会代际+1 把加载中的线程顶替弃货，
    // 连点比加载快时永远加载不完，主页涟漪转不停、会话起不来（2026-09-17 用户实测复现）。
    // 与代际机制分工：代际管「被顶替后正确退货」，本标记管「根本不许顶替」
    @Volatile
    private var initInFlight = false

    // 初始化互斥锁：串行化模型创建（每个 SenseVoice 约 200MB，并发创建会 OOM）
    // 跨 Service 实例共享：旧识别线程未退出前，新会话不能再创建第二套 200MB 原生模型。
    private val initLock = NativeModelInitLock.lock

    // 仅持有跨进程句音频判决入口；主进程不得加载 ORT 1.20 原生库。
    private data class RemoteDecisionSession(val client: ContentProviderClient, val token: String)
    @Volatile private var audioDecisionSession: RemoteDecisionSession? = null
    @Volatile private var decisionIpcUnavailable = false
    private val decisionInitLock = Any()
    @Volatile private var decisionInitThread: Thread? = null
    private var decisionInitRequestedGeneration = 0
    private var decisionInitAttemptedGeneration = -1
    private val decisionExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(1),
        ThreadFactory { task -> Thread(task, "audio-decision-ipc").apply { isDaemon = true } }
    )

    private fun isDecisionIpcBlocked(): Boolean = decisionIpcUnavailable ||
        SystemClock.elapsedRealtime() < audioDecisionBlockedUntil

    private fun markDecisionIpcUnavailable() {
        decisionIpcUnavailable = true
        audioDecisionBlockedUntil = SystemClock.elapsedRealtime() + AUDIO_DECISION_RETRY_BACKOFF_MS
    }

    private fun initRemoteDecision(): RemoteDecisionSession? = synchronized(AUDIO_DECISION_CONNECT_LOCK) {
        if (!AudioReviewRequest.AVAILABLE) return@synchronized null
        if (isDecisionIpcBlocked()) return@synchronized null
        val client = try {
            contentResolver.acquireUnstableContentProviderClient(AudioDecisionProvider.URI)
        } catch (error: Throwable) {
            Log.e(TAG, "AUDIO_DECISION 无法启动独立进程，本会话使用基础识别", error)
            markDecisionIpcUnavailable()
            return@synchronized null
        }
        if (client == null) {
            markDecisionIpcUnavailable()
            return@synchronized null
        }
        val session = RemoteDecisionSession(client, java.util.UUID.randomUUID().toString())
        try {
            if (callRemoteDecision(session, AudioDecisionProvider.INIT,
                    Bundle().apply { putBoolean(AudioDecisionProvider.M6_SHADOW, m6ShadowEnabled) },
                    AUDIO_DECISION_INIT_TIMEOUT_MS)
                    ?.getBoolean(AudioDecisionProvider.READY) == true) {
                audioDecisionBlockedUntil = 0L
                Log.i(TAG, "AUDIO_DECISION 独立进程初始化成功")
                session
            } else {
                Log.e(TAG, "AUDIO_DECISION 初始化失败或超时，本会话继续使用基础识别")
                markDecisionIpcUnavailable()
                releaseRemoteDecision(session)
                null
            }
        } catch (error: Throwable) {
            Log.e(TAG, "AUDIO_DECISION 独立进程连接失败，本会话继续使用基础识别", error)
            markDecisionIpcUnavailable()
            releaseRemoteDecision(session)
            null
        }
    }

    /** 二审模型在基础识别已经开始后单独初始化；失败不会挡住普通聆听。
     *  2026-09-30 D 阶段：Debug 构建附带 m6 全类头 shadow 加载（只算提案不改变动作）——
     *  Release 恒 false（任务书 D：OFF/Release 零新增加载）。 */
    private val m6ShadowEnabled: Boolean
        get() = AudioReviewRequest.AVAILABLE &&
            (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private fun startRemoteDecisionInit(generation: Int) {
        if (!recording || !AudioDecision.isEnabled(applicationContext) || isDecisionIpcBlocked()) return
        synchronized(decisionInitLock) {
            decisionInitRequestedGeneration = generation
            if (!recording || !AudioDecision.isEnabled(applicationContext) || isDecisionIpcBlocked()) return
            if (audioDecisionSession != null || decisionInitAttemptedGeneration == generation) return
            if (decisionInitThread?.isAlive == true) return

            decisionInitAttemptedGeneration = generation
            val worker = Thread({
                val currentThread = Thread.currentThread()
                val pending = runCatching { initRemoteDecision() }.getOrElse { error ->
                    markDecisionIpcUnavailable()
                    Log.e(TAG, "AUDIO_DECISION 初始化异常，本会话继续使用基础识别", error)
                    null
                }
                var adopted = false
                if (pending != null) synchronized(decisionInitLock) {
                    if (recording && sessionGeneration == generation &&
                        AudioDecision.isEnabled(applicationContext) && !isDecisionIpcBlocked() &&
                        audioDecisionSession == null) {
                        audioDecisionSession = pending
                        adopted = true
                    }
                }
                if (!adopted) releaseRemoteDecision(pending)

                var retryGeneration: Int? = null
                synchronized(decisionInitLock) {
                    if (decisionInitThread === currentThread) decisionInitThread = null
                    if (!isDecisionIpcBlocked() && recording && AudioDecision.isEnabled(applicationContext) &&
                        audioDecisionSession == null && decisionInitRequestedGeneration > generation) {
                        retryGeneration = decisionInitRequestedGeneration
                    }
                }
                retryGeneration?.let(::startRemoteDecisionInit)
            }, "audio-decision-init").apply { isDaemon = true }
            decisionInitThread = worker
            worker.start()
        }
    }

    /** ContentProviderClient 只在单线程 executor 中调用；Android 文档明确它不是线程安全对象。 */
    private fun callRemoteDecision(
        session: RemoteDecisionSession,
        method: String,
        extras: Bundle?,
        timeoutMs: Long,
    ): Bundle? {
        if (isDecisionIpcBlocked()) return null
        val request = Bundle().apply {
            putString(AudioDecisionProvider.SESSION, session.token)
            extras?.let { putAll(it) }
        }
        val task = runCatching {
            decisionExecutor.submit<Bundle?> { session.client.call(method, null, request) }
        }.getOrElse { error ->
            Log.e(TAG, "AUDIO_DECISION 请求未能排队：$method", error)
            if (method != AudioDecisionProvider.SHUTDOWN) markDecisionIpcUnavailable()
            return null
        }
        return try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            task.cancel(true)
            if (method != AudioDecisionProvider.SHUTDOWN) markDecisionIpcUnavailable()
            Log.e(TAG, "AUDIO_DECISION 请求超时 ${timeoutMs}ms：$method，本会话不再向该连接发送请求")
            null
        } catch (e: InterruptedException) {
            task.cancel(true)
            Thread.currentThread().interrupt()
            if (method != AudioDecisionProvider.SHUTDOWN) markDecisionIpcUnavailable()
            Log.w(TAG, "AUDIO_DECISION 请求线程被中断：$method")
            null
        } catch (e: Throwable) {
            task.cancel(true)
            if (method != AudioDecisionProvider.SHUTDOWN) markDecisionIpcUnavailable()
            Log.e(TAG, "AUDIO_DECISION IPC 失败：$method", e.cause ?: e)
            null
        }
    }

    private fun decideRemote(session: RemoteDecisionSession?, pcm: FloatArray): AudioDecisionOutcome {
        if (session == null) return AudioDecisionOutcome(null, null, 0L, "client_unavailable")
        val reply = callRemoteDecision(
            session, AudioDecisionProvider.DECIDE,
            Bundle().apply { putFloatArray(AudioDecisionProvider.PCM, pcm) }, 2500L,
        ) ?: run {
            markDecisionIpcUnavailable()
            if (audioDecisionSession === session) audioDecisionSession = null
            releaseRemoteDecision(session)
            DiagnosticsHelper.log("二审 IPC 超时或进程失联，本会话回退原命令且不再重试")
            return AudioDecisionOutcome(null, null, 0L, "ipc_timeout_or_dead")
        }
        return AudioDecisionOutcome(
            decision = reply.getString(AudioDecisionProvider.RESULT),
            confidence = if (reply.containsKey(AudioDecisionProvider.CONFIDENCE))
                reply.getFloat(AudioDecisionProvider.CONFIDENCE) else null,
            latencyMs = reply.getLong(AudioDecisionProvider.LATENCY_MS, 0L),
            fallbackReason = reply.getString(AudioDecisionProvider.FALLBACK_REASON),
            encoderMs = reply.getLong(AudioDecisionProvider.ENCODER_MS, 0L),
            headMs = reply.getLong(AudioDecisionProvider.HEAD_MS, 0L),
            // M6 shadow 提案（2026-09-30 D）：label:prob,... 解析；未加载为 null
            m6Top = reply.getString(AudioDecisionProvider.M6_TOP)?.split(",")?.mapNotNull {
                val i = it.indexOf(':')
                if (i <= 0) null else it.substring(0, i) to it.substring(i + 1).toFloatOrNull()
            }?.filter { it.second != null }?.map { it.first to it.second!! },
            numTop = reply.getString(AudioDecisionProvider.NUM_TOP)?.split(",")?.mapNotNull {
                val i = it.indexOf(':')
                if (i <= 0) null else it.substring(0, i) to it.substring(i + 1).toFloatOrNull()
            }?.filter { it.second != null }?.map { it.first to it.second!! },
            numSegmentTop = reply.getString(AudioDecisionProvider.NUM_SEGMENT_TOP)?.split(",")?.mapNotNull {
                val i = it.indexOf(':')
                if (i <= 0) null else it.substring(i+1).toFloatOrNull()?.let { p -> it.substring(0,i) to p }
            },
            numSegmentHeadUs = reply.getLong(AudioDecisionProvider.NUM_SEGMENT_HEAD_US,0L),
            numPairTop = reply.getString(AudioDecisionProvider.NUM_PAIR_TOP)?.split(",")?.mapNotNull {
                val i = it.indexOf(':')
                if (i <= 0) null else it.substring(i+1).toFloatOrNull()?.let { p -> it.substring(0,i) to p }
            },
            numPairHeadUs = reply.getLong(AudioDecisionProvider.NUM_PAIR_HEAD_US,0L),
            cursorTop = reply.getString(AudioDecisionProvider.CURSOR_TOP)?.split(",")?.mapNotNull {
                val i = it.indexOf(':')
                if (i <= 0) null else it.substring(i+1).toFloatOrNull()?.let { p -> it.substring(0,i) to p }
            },
            cursorHeadUs = reply.getLong(AudioDecisionProvider.CURSOR_HEAD_US,0L),
        )
    }

    /** 先在 IPC 队列尾向 provider 归还 session，再关闭 client，避免与在途 call 并发。 */
    private fun releaseRemoteDecision(session: RemoteDecisionSession?) {
        if (session == null) return
        runCatching {
            decisionExecutor.execute {
                try {
                    val extras = Bundle().apply { putString(AudioDecisionProvider.SESSION, session.token) }
                    val reply = session.client.call(AudioDecisionProvider.SHUTDOWN, null, extras)
                    reply?.getString(AudioDecisionProvider.STATS)?.let {
                        Log.i(TAG, it)
                        DiagnosticsHelper.log(it)
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "AUDIO_DECISION session 释放失败", e)
                } finally {
                    runCatching { session.client.close() }
                }
            }
        }.onFailure { error -> Log.w(TAG, "AUDIO_DECISION client 释放任务未能排队", error) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        UsageLog.init(applicationContext)   // 幂等：加载使用记录
        CrashCatcher.register(applicationContext)   // v0.43.0：崩溃记录器（幂等）
        // 飞行记录仪（v0.51.0）黑匣子终检：上次会话的出生档还在 = 它没落地（进程被杀/崩溃，当时无法记录）。
        // 在此事后追认一条使用记录（任何启动形式必经：真实会话/SIMULATE/探针）；检测即销档防重复补记。
        // 活体检查：本进程会话还在录（如会话中收到停止/重开/注入）时档属于活会话，不是孤儿——
        // 真机验收 A 组实锤的误报（会话 21:36:44 出生、21:36:59 注入退出，终检把活会话当失踪）
        val bb = getSharedPreferences("app", MODE_PRIVATE)
        val orphan = bb.getLong(KEY_SESSION_ACTIVE_SINCE, 0L)
        if (orphan > 0L && !recording) {
            val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
            UsageLog.appendEvent("→ 上次会话异常结束（${fmt.format(java.util.Date(orphan))} 开始）")
            Log.w(TAG, "BLACKBOX 上次会话无结束记录（开始于 $orphan），已补记异常终止")
            bb.edit().remove(KEY_SESSION_ACTIVE_SINCE).apply()
        }
        // v0.56.26 商用门禁：开发期测试入口（SIMULATE 注入/文本探针/崩溃触发/回声台/ASR 台）
        // 仅 Debug 构建生效，Release 构建一律忽略——公开发行包不含任何远程调试后门
        val debugBuild = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        // 用户移除二审后，旧诊断入口也不得加载模型、推理或占麦。
        if (!AudioReviewRequest.AVAILABLE && intent?.action in setOf(ACTION_DECISION_PROBE, ACTION_M6_PCM_PROBE)) {
            Log.i(TAG, "声音二审已移除，忽略旧诊断入口")
            if (!recording && !initInFlight) {
                // 兼容 startForegroundService 的生命周期，随后立即收掉通知。
                createChannelIfNeeded()
                startForeground(NOTIFICATION_ID, buildNotification("语音控制"))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(startId)
            }
            return START_NOT_STICKY
        }
        if (!debugBuild && intent?.action in setOf(
                ACTION_SIMULATE, ACTION_TEXT_PROBE, ACTION_CRASH_TEST,
                ACTION_ASR_TEST, ACTION_ECHO_TEST, ACTION_ECHO_STOP, ACTION_DECISION_PROBE,
                ACTION_M6_PCM_PROBE
            )
        ) {
            Log.w(TAG, "Release 构建忽略调试动作: ${intent?.action}")
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_STOP) {
            releaseAndStop("用户退出")
            return START_NOT_STICKY
        }

        // 输入框文本操作探针（开发期诊断，Release 由 DEBUG 门禁自动禁用）：验证微信等输入框的改文本/光标/粘贴可行性。
        // 不占麦不进会话；前置条件=目标聊天页已打开且输入框可见
        if (intent?.action == ACTION_TEXT_PROBE) {
            createChannelIfNeeded()
            startForeground(NOTIFICATION_ID, buildNotification("文本探针"))
            Thread {
                runCatching { VoiceControlService.textProbe() }
                runCatching {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }.start()
            return START_NOT_STICKY
        }

        // 音频二审延迟探针（v0.58.0-enhanced 开发埋点）：不占麦，用合成 2s 音频直接测
        // fbank+LFR+CMVN+encoder+头 的真机端到端耗时
        if (intent?.action == ACTION_DECISION_PROBE) {
            if (recording || initInFlight) {
                Log.w(TAG, "DECISION_PROBE 忽略：当前会话正在运行或初始化")
                return START_NOT_STICKY
            }
            createChannelIfNeeded()
            startForeground(NOTIFICATION_ID, buildNotification("二审延迟探针"))
            Thread {
                var session: RemoteDecisionSession? = null
                try {
                    session = initRemoteDecision()
                    val pcm = FloatArray(32000) { Math.sin(it * 0.02).toFloat() * 0.3f }
                    val t0 = SystemClock.elapsedRealtime()
                    val decision = decideRemote(session, pcm)
                    val dt = SystemClock.elapsedRealtime() - t0
                    // 无麦克风构造一次正式 ASR，核对两个进程的原生库都能加载。
                    val asrReady = runCatching {
                        synchronized(initLock) {
                            createRecognizer()?.let { it.release(); true } ?: false
                        }
                    }.getOrElse { error ->
                        Log.e(TAG, "DECISION_PROBE ASR 原生库加载失败", error)
                        false
                    }
                    val report = "DECISION_PROBE 真机二审耗时=${dt}ms decision=${decision.decision} conf=${decision.confidence} fallback=${decision.fallbackReason} asrReady=$asrReady remoteReady=${session != null} at=${System.currentTimeMillis()}"
                    Log.i(TAG, report)
                    runCatching {
                        java.io.File(getFilesDir(), "decision_probe.txt")
                            .appendText(report + "\n", Charsets.UTF_8)
                    }
                } finally {
                    releaseRemoteDecision(session)
                    // 探针执行期间可能收到正式启动；不要因此移除正式会话的通知或停止服务。
                    if (!recording && !initInFlight) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }.start()
            return START_NOT_STICKY
        }

        // M6 固定 PCM 一致性探针（2026-09-30 D 复核①，Debug 限定）：只推理不派发动作。
        // 读 probe_pc.json（PC 端 m6_probe.py gen 推到 /data/local/tmp）中列出的 wav 文件，
        // 逐条 16k 重采样+trim（与 PC 相同预处理）→ 生产 decideDetailed 链（真实 encoder
        // pooled→音量头+m6 头）→ 写 files/m6_android_probe.json，adb pull 后 PC compare。
        if (intent?.action == ACTION_M6_PCM_PROBE) {
            if (recording || initInFlight) {
                Log.w(TAG, "M6_PCM_PROBE 忽略：会话运行中")
                return START_NOT_STICKY
            }
            createChannelIfNeeded()
            startForeground(NOTIFICATION_ID, buildNotification("M6 一致性探针"))
            Thread {
                var session: RemoteDecisionSession? = null
                try {
                    session = initRemoteDecision()
                    val sess = session
                    if (sess == null) {
                        Log.e(TAG, "M6_PCM_PROBE：远程进程不可用")
                        return@Thread
                    }
                    // 通知 provider 加载 m6（探针专用——与正式会话同链）
                    callRemoteDecision(sess, AudioDecisionProvider.INIT,
                        Bundle().apply {
                            putString(AudioDecisionProvider.SESSION, sess.token)
                            putBoolean(AudioDecisionProvider.M6_SHADOW, true)
                        }, AUDIO_DECISION_INIT_TIMEOUT_MS)
                    val json = java.io.File("/data/local/tmp/probe_pc.json")
                    if (!json.isFile) {
                        Log.e(TAG, "M6_PCM_PROBE：/data/local/tmp/probe_pc.json 不存在（先 adb push）")
                        return@Thread
                    }
                    val cases = org.json.JSONArray(json.readText(Charsets.UTF_8))
                    val out = org.json.JSONArray()
                    for (i in 0 until cases.length()) {
                        val c = cases.getJSONObject(i)
                        val wavPath = c.getString("pcm_path")
                        // PC 侧路径 E:\... → 设备侧 /data/local/tmp/m6probe/<basename>
                        val devPath = "/data/local/tmp/m6probe/" + wavPath.substringAfterLast('\\')
                            .substringAfterLast('/')
                        val f = java.io.File(devPath)
                        if (!f.isFile) {
                            Log.w(TAG, "M6_PCM_PROBE 缺文件: $devPath")
                            continue
                        }
                        val pcm = readWav16k(f) ?: continue
                        val trimmed = trimProbe(pcm)
                        if (trimmed.size < 2400) continue
                        val oc = decideRemote(sess, trimmed)
                        out.put(org.json.JSONObject()
                            .put("file", c.getString("file"))
                            .put("pooled_first8", org.json.JSONArray())   // pooled 不出 IPC——以 vol/m6 输出对照
                            .put("vol_decision", oc.decision ?: "null")
                            .put("vol_conf", oc.confidence ?: -1.0)
                            .put("m6_top", oc.m6Top?.joinToString(",") { "${it.first}:${it.second}" } ?: "")
                            .put("num_top", oc.numTop?.joinToString(",") { "${it.first}:${it.second}" } ?: "")
                            .put("num_segment_top", oc.numSegmentTop?.joinToString(",") { "${it.first}:${it.second}" } ?: "")
                            .put("num_segment_head_us",oc.numSegmentHeadUs)
                            .put("num_pair_top",oc.numPairTop?.joinToString(",") { "${it.first}:${it.second}" } ?: "")
                            .put("num_pair_head_us",oc.numPairHeadUs)
                            .put("cursor_top",oc.cursorTop?.joinToString(",") { "${it.first}:${it.second}" } ?: "")
                            .put("latency_ms",oc.latencyMs).put("encoder_ms",oc.encoderMs)
                            .put("cursor_head_us",oc.cursorHeadUs))
                    }
                    java.io.File(getFilesDir(), "m6_android_probe.json")
                        .writeText(out.toString(1), Charsets.UTF_8)
                    Log.i(TAG, "M6_PCM_PROBE 完成：${out.length()} cases → files/m6_android_probe.json")
                } finally {
                    releaseRemoteDecision(session)
                    if (!recording && !initInFlight) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }.start()
            return START_NOT_STICKY
        }

        // 崩溃触发后门（开发期诊断，Release 由 DEBUG 门禁自动禁用）：主动抛空指针验证 CrashCatcher 记录→导出链路。
        // 必须不在录音线程：崩溃由未捕获异常处理器记录后原样交还系统（行为=真实闪退）
        if (intent?.action == ACTION_CRASH_TEST) {
            createChannelIfNeeded()
            startForeground(NOTIFICATION_ID, buildNotification("崩溃测试"))
            Thread {
                Thread.sleep(500)   // 等 startForeground 落地，避免被系统当成 FGS 超时而非测试崩溃
                throw NullPointerException("CRASH_TEST 主动测试崩溃")
            }.start()
            return START_NOT_STICKY
        }

        // 回声测试台（开发期专用）：外放命令词音频，复现/验证「抖音视频声音被误识别」
        if (intent?.action == ACTION_ECHO_TEST) {
            startEchoTest()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_ECHO_STOP) {
            stopEchoTest()
            return START_NOT_STICKY
        }

        // 离线 ASR 测试台：静音、不占麦，用 wav 文件直接测识别准确率
        if (intent?.action == ACTION_ASR_TEST) {
            val wav = intent.getStringExtra(EXTRA_WAV) ?: "numbers.wav"
            val score = intent.getFloatExtra(EXTRA_SCORE, HOTWORDS_SCORE)
            runOfflineAsrTest(wav, score)
            return START_NOT_STICKY
        }

        // 测试注入（仅开发期；Release 由 DEBUG 门禁自动禁用）：
        // 修复验证闭环的关键——bug 必须先在真机重放通过，才允许宣称「修好」
        if (intent?.action == ACTION_SIMULATE) {
            val text = intent.getStringExtra(EXTRA_TEXT)?.replace(" ", "")
            if (!text.isNullOrBlank()) {
                Log.i(TAG, "SIMULATE 注入: $text")
                val inSession = recording
                if (!inSession) {
                    // startForegroundService 启动的服务必须调 startForeground，否则 Android 14+
                    // 直接崩整个进程——无障碍服务同进程陪葬，系统标「此服务出现故障」、胶囊弹不出
                    // （2026-09-11 深夜事故根因，用户实拍）。测试注入也必须合法前台化再走。
                    createChannelIfNeeded()
                    startForeground(NOTIFICATION_ID, buildNotification("测试注入"))
                    recording = true // 放行 onRecognized 的会话守卫
                }
                try {
                    onRecognized(text)
                } finally {
                    if (!inSession) {
                        recording = false
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
            return START_NOT_STICKY
        }

        // 已在会话中只切换助手，不重新占麦或重置时限。
        if (recording) {
            enterFromSettings()
            return START_NOT_STICKY
        }

        // v0.55.7：启动加载中重复点击 → 直接忽略，绝不重启模型加载（分工见 initInFlight 注释）
        if (initInFlight) {
            Log.i(TAG, "启动请求忽略：模型加载已在进行中（重复点击防抖）")
            return START_NOT_STICKY
        }

        createChannelIfNeeded()
        startForeground(NOTIFICATION_ID, buildNotification("正在聆听"))
        // 模型加载秒级耗时，放后台线程：不阻塞主线程（ANR 风险），加载完成前不占麦。
        // 用「会话代际 + 初始化互斥锁」防并发初始化：
        //   代际——加载期间退出再立刻重开，旧线程发现被顶替就地释放资源，绝不双占麦 / 泄漏；
        //   互斥锁——同一时刻只允许一个线程创建重模型（每个 SenseVoice 约 200MB，并发创建会 OOM）。
        stopRequested = false
        initInFlight = true
        val myGen = ++sessionGeneration
        stopLab()
        recentMotion = null
        val confirmationMinutes = SessionTiming.decode(runCatching {
            getSharedPreferences("app", MODE_PRIVATE).getString(SessionTiming.PREF_CONFIRMATIONS, null)
        }.getOrNull())
        thread(name = "voice-init") {
            try {
                var committedSession: RecognitionSessionIdentity? = null
                synchronized(initLock) {
                    // 锁内重新核对待办：前面已有线程在创建时，本次可能已作废
                    if (isSessionStale(myGen)) return@thread
                    val rec = createRecognizer()
                    if (rec == null) {
                        Log.e(TAG, "模型初始化失败，不占用麦克风")
                        if (isSessionCurrent(myGen)) stopSelf()
                        return@thread
                    }
                    if (isSessionStale(myGen)) { runCatching { rec.release() }; return@thread }
                    val v = createVad()
                    if (v == null) {
                        Log.e(TAG, "VAD 初始化失败，不占用麦克风")
                        runCatching { rec.release() }
                        if (isSessionCurrent(myGen)) stopSelf()
                        return@thread
                    }
                    if (isSessionStale(myGen)) {
                        runCatching { rec.release() }; runCatching { v.release() }
                        return@thread
                    }
                    val microphoneStart = SystemClock.elapsedRealtime()
                    if (!startMicrophone(desiredMicrophone())) {
                        Log.e(TAG, "麦克风初始化失败")
                        runCatching { rec.release() }; runCatching { v.release() }
                        if (isSessionCurrent(myGen)) stopSelf()
                        return@thread
                    }
                    if (isSessionStale(myGen)) {
                        // 麦克风已启动却被新会话顶替：还麦 + 清理本地资源
                        releaseMicrophone()
                        runCatching { rec.release() }; runCatching { v.release() }
                        return@thread
                    }
                    // 全部成功且仍是当前会话 → 锁内提交字段（防锁外提交被插队），锁外启动识别线程。
                    // 2026-10-02：标签/句序先发布，再允许聆听；否则线程可能永久拿着空或上一会话标签。
                    recognizer = rec
                    vad = v
                    committedSession = RecognitionSessionIdentity.commit(myGen,
                        java.util.UUID.randomUUID().toString().take(6)) { identity ->
                        sessionTag = identity.tag
                        utteranceSeq = 0
                    }
                    sessionTiming = SessionTiming(microphoneStart, confirmationMinutes)
                    recording = true
                }
                val loopSession = committedSession
                if (loopSession != null) {
                    val timing = sessionTiming ?: return@thread
                    handler.post {
                        if (isSessionStale(myGen) || !recording || sessionTiming !== timing) return@post
                        registerScreenOffReceiver()
                        if (getSystemService(android.os.PowerManager::class.java)?.isInteractive == false) {
                            releaseAndStop("锁屏自动释放")
                            return@post
                        }
                        if (stopExpiredSession()) return@post
                        scheduleRound(timing)
                        acquireScreenLock()
                        VoiceControlService.showBar(restoreBarStatus)
                        SessionState.phase = SessionState.Phase.LISTENING
                        watchMicrophoneMode()
                        if (!recording) return@post
                        enterFromSettings()
                        Log.i(TAG, "SESSION_COMMIT 模型加载完成，会话落地开始聆听（gen=${loopSession.generation} tag=${loopSession.tag}）")
                        startRemoteDecisionInit(myGen)
                        recordThread = thread(name = "voice-recognition") { recognitionLoop(loopSession) }
                    }
                }
            } finally {
                // 无论落地/夭折/失败，线程结束即清在途标记，放行下一次启动（v0.55.7）
                initInFlight = false
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        LabAssistantSession.clearRequest()
        stopRequested = true
        recording = false
        stopLab()
        stopWatchingMicrophoneMode()
        runCatching { unregisterReceiver(screenOffReceiver) }
        sessionTiming = null
        handler.removeCallbacks(hardStopRunnable)
        handler.removeCallbacks(watchdogRunnable)
        handler.removeCallbacks(warnRunnable)
        // 2026-09-30 边界：onDestroy 兜底也留准确中止结果——正常退出路径已走 releaseAndStop
        // （写回「会话结束」并把任务清空），这里只覆盖系统直接销毁、未走统一出口的罕见情形
        repeatTask?.let { task ->
            repeatRunnable?.let(handler::removeCallbacks)
            repeatTask = null
            repeatRunnable = null
            task.cancel(CommandRouting.RepeatTask.CancelReason.SERVICE_DESTROYED)
        }
        VoiceControlService.hideBar()
        val releasedId = releaseMicrophone()
        releaseScreenLock()
        micReleaseReceipt(releasedId, 100L)
        teardownNativeAsync() // recognizer/vad 等识别线程退出后再释放，防 use-after-free
        super.onDestroy()
    }

    /** 注册锁屏广播（SCREEN_OFF）：锁屏立即释放麦克风，保证黑屏时随时能唤起小爱 */
    /** 读 wav → 16k mono float（M6 探针用；标准 16bit PCM，与 PC load16k 同语义） */
    private fun readWav16k(f: java.io.File): FloatArray? {
        return try {
            val bytes = f.readBytes()
            var idx = 12
            var dataOfs = -1
            var dataLen = 0
            while (idx + 8 <= bytes.size) {
                val id = String(bytes, idx, 4, Charsets.US_ASCII)
                val len = ((bytes[idx + 4].toInt() and 0xff) or ((bytes[idx + 5].toInt() and 0xff) shl 8)
                    or ((bytes[idx + 6].toInt() and 0xff) shl 16) or ((bytes[idx + 7].toInt() and 0xff) shl 24))
                if (id == "data") {
                    dataOfs = idx + 8; dataLen = len; break
                }
                idx += 8 + len + (len and 1)
            }
            if (dataOfs < 0 || dataLen < 2) return null
            val n = dataLen / 2
            val pcm = FloatArray(n)
            for (i in 0 until n) {
                val v = ((bytes[dataOfs + 2 * i].toInt() and 0xff) or (bytes[dataOfs + 2 * i + 1].toInt() shl 8))
                pcm[i] = v / 32768f
            }
            pcm
        } catch (e: Throwable) {
            Log.w(TAG, "readWav16k 失败: ${f.path}", e)
            null
        }
    }

    /** 与 PC trim 同语义（阈值 0.008）——M6 探针用 */
    private fun trimProbe(x: FloatArray): FloatArray {
        var start = 0
        var end = x.size - 1
        while (start < x.size && Math.abs(x[start]) <= 0.008f) start++
        while (end > start && Math.abs(x[end]) <= 0.008f) end--
        return if (start >= end) x else x.copyOfRange(start, end + 1)
    }

    private fun registerScreenOffReceiver() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
            }
        }
    }

    /** 创建离线识别器（SenseVoice，非流式整句识别）；返回本地对象，由调用方决定提交或释放 */
    private fun createRecognizer(hotwordsScore: Float = HOTWORDS_SCORE): OfflineRecognizer? {
        return try {
            val hotwordsFile = writeHotwords()
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(
                        model = "commands.onnx",
                        language = "zh",
                        useInverseTextNormalization = false,
                    ),
                    tokens = "tokens.txt",
                    numThreads = 4, // 2→4（2026-09-09 提速）：整句解码更快，代价仅会话期略增功耗
                    debug = false,
                    provider = "cpu",
                ),
                decodingMethod = "greedy_search", // 禁区：beam search 实测 native 崩进程（2026-09-12 复现，热词实验后回退）
                // 热词（contextual biasing）：让解码时偏向命令词表，从源头减少「向右→鲜花」这类听岔
                hotwordsFile = hotwordsFile,
                hotwordsScore = hotwordsScore,
            )
            val r = OfflineRecognizer(assets, config)
            Log.i(TAG, "识别器初始化成功（SenseVoice）")
            r
        } catch (e: Exception) {
            Log.e(TAG, "识别器初始化失败", e)
            null
        }
    }

    /** 创建 VAD（silero 深度学习语音活动检测，判断一句话的起止）；返回本地对象 */
    private fun createVad(previewGap: Float? = null): Vad? {
        return try {
            val config = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = "silero_vad.onnx",
                    // v0.38.0 起按用户灵敏度滑块读取（格 5 = 0.60f 恰为历史常量，默认零变化）：
                    // 越高门槛越低，小声/口齿不清才"开得了闸"；映射见 RecognitionSensitivity
                    threshold = RecognitionSensitivity.vadThreshold(
                        RecognitionSensitivity.level(applicationContext)
                    ),
                    // v0.55.2 起 0.3s（说完到动手延迟的大头）：短换气 (<0.3s) 不被斩断，
                    // 长换气贴线——出现句子被拦腰斩断就回退 0.35/0.4（历史：0.5→0.4 v0.18→0.3 v0.55.2）。
                    // v0.54.0 弱声专档（9~10 格）另放宽到 0.55s：构音障碍者字间停顿长，窗口太短会斩句
                    minSilenceDuration = previewGap ?: RecognitionSensitivity.minSilence(
                        RecognitionSensitivity.level(applicationContext)
                    ),
                    minSpeechDuration = RecognitionSensitivity.minSpeech(
                        RecognitionSensitivity.level(applicationContext)
                    ),
                    windowSize = EndpointPreview.WINDOW,
                    // v0.54.0 弱声专档放宽到 5s：慢语速长句不被腰斩；其余格 3s 不变
                    maxSpeechDuration = RecognitionSensitivity.maxSpeech(
                        RecognitionSensitivity.level(applicationContext)
                    ),
                ),
                sampleRate = SAMPLE_RATE,
                numThreads = 1,
                debug = false,
                provider = "cpu",
            )
            val v = Vad(assets, config)
            Log.i(TAG, "VAD 初始化成功（minSilence=${config.sileroVadModelConfig.minSilenceDuration}s threshold=${config.sileroVadModelConfig.threshold}）")
            v
        } catch (e: Exception) {
            Log.e(TAG, "VAD 初始化失败", e)
            null
        }
    }

    /** 本 init 线程是否已被新会话顶替（代际过期或已请求停止） */
    private fun isSessionStale(myGen: Int): Boolean = stopRequested || sessionGeneration != myGen

    /** 是否仍是当前活跃会话（未被顶替且未停止） */
    private fun isSessionCurrent(myGen: Int): Boolean = !isSessionStale(myGen)

    /** 把命令词表写成热词文件，返回文件绝对路径（词表为空则返回空串、跳过热词） */
    private fun writeHotwords(): String {
        // v0.42.0：并入用户自定义常用词（人名/地名）——来源只增不减，指令词 8.0 分照旧；
        // 撞车词已在准入时被 CustomVocab.validateWord 拦截（commandCollision），不会到这里
        val words = (currentMatcher().hotwords() + SpokenTargetRouting.standard.appNames + NUMBER_HOTWORDS +
            REPEAT_HOTWORDS + CustomVocab.all(applicationContext)).distinct()
        if (words.isEmpty()) {
            Log.w(TAG, "命令词表为空，跳过热词")
            return ""
        }
        // 本模型 tokens 是「字符级」的（每个汉字一个 token），
        // 热词必须写成「字与字之间用空格分隔」，否则会被当成一个不存在的整词而失效。
        val lines = words
            .filter { it.all { c -> c.code in 0x4E00..0x9FFF } }   // 只保留纯汉字词
            .map { it.toCharArray().joinToString(" ") }
        if (lines.isEmpty()) {
            Log.w(TAG, "没有可用的中文热词")
            return ""
        }
        val file = File(filesDir, "hotwords.txt")
        file.writeText(lines.joinToString("\n"), Charsets.UTF_8)
        Log.i(TAG, "热词文件已生成：${lines.size} 个 -> ${file.absolutePath}")
        return file.absolutePath
    }

    /**
     * 启动麦克风。
     *
     * 音频源用 VOICE_COMMUNICATION 而非 VOICE_RECOGNITION —— 这是「外放声音被误识别成命令」的根治点：
     * 实测本机 /vendor/etc/audio_effects.xml 只给 voice_communication 挂了 aec/ns/agc 前处理链，
     * VOICE_RECOGNITION 一个都没有，所以抖音外放的人声被原样拾取、精确识别成「向上滑动」（已真机复现）。
     * VOICE_COMMUNICATION 是 Android 官方为通话/语音助手设计的源，系统自动做回声消除。
     * 再显式 attach AEC/NS/AGC 作双保险（部分 ROM 的 preprocess 配置不全）。
     */
    @Synchronized
    private fun startMicrophone(profile: CallMicrophone): Boolean {
        if (profile == CallMicrophone.YIELD || stopRequested) return false
        // 其他应用占用麦克风时，本路可能暂时静音但仍有录音权限。共享切换由原策略处理。
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "麦克风权限不可用，跳过本次收音初始化")
            return false
        }
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val source = if (profile == CallMicrophone.SHARED) MediaRecorder.AudioSource.VOICE_RECOGNITION
            else MediaRecorder.AudioSource.VOICE_COMMUNICATION
        val recorder = try {
            AudioRecord.Builder().setAudioSource(source)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(if (minBuf > 0) minBuf * 2 else 8192)
                .apply { if (Build.VERSION.SDK_INT >= 30) setPrivacySensitive(false) }
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "系统未能建立麦克风通道 $profile", e)
            return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return false
        }
        audioRecord = recorder
        if (profile == CallMicrophone.DAILY) attachAudioEffects(recorder.audioSessionId)
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val listener = object : AudioManager.AudioRecordingCallback() {
                    override fun onRecordingConfigChanged(configs: List<android.media.AudioRecordingConfiguration>) {
                        if (audioRecord === recorder && recording) refreshMicrophoneMode()
                    }
                }
                runCatching {
                    recorder.registerAudioRecordingCallback(mainExecutor, listener)
                    recorderChanges = listener
                }
            }
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            micProfile = profile
            callMicSilenced = null
            DiagnosticsHelper.log("麦克风已启动：$profile，输入源=$source")
            true
        } catch (e: Exception) {
            Log.e(TAG, "startRecording 失败", e)
            detachRecorderCallback(recorder)
            detachAudioEffects()
            recorder.release()
            audioRecord = null
            false
        }
    }

    private fun detachRecorderCallback(recorder: AudioRecord?) {
        val listener = recorderChanges ?: return
        recorderChanges = null
        if (Build.VERSION.SDK_INT >= 29) runCatching { recorder?.unregisterAudioRecordingCallback(listener) }
    }

    private fun desiredMicrophone(): CallMicrophone {
        val mode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_INVALID)
        return CallMicrophone.select(mode, Build.VERSION.SDK_INT, VoiceControlService.isReady())
    }

    private fun watchMicrophoneMode() {
        if (Build.VERSION.SDK_INT >= 29) {
            val changes = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: List<android.media.AudioRecordingConfiguration>) {
                    if (recordingChanges === this) refreshMicrophoneMode()
                }
            }
            runCatching {
                audioManager.registerAudioRecordingCallback(changes, handler)
                recordingChanges = changes
            }
        }
        if (Build.VERSION.SDK_INT >= 31) {
            val listener = AudioManager.OnModeChangedListener { refreshMicrophoneMode() }
            runCatching {
                audioManager.addOnModeChangedListener(mainExecutor, listener)
                removeModeListener = { audioManager.removeOnModeChangedListener(listener) }
            }
        }
        refreshMicrophoneMode()
    }

    private fun stopWatchingMicrophoneMode() {
        recordingChanges?.let { runCatching { audioManager.unregisterAudioRecordingCallback(it) } }
        recordingChanges = null
        capturePolicy.reset()
        handler.removeCallbacks(checkMicMode)
        runCatching { removeModeListener?.invoke() }
        removeModeListener = null
        callEndDelay = CallEndDelay()
    }

    // 在主线程响应通话接通和结束。全程只读取系统状态，录音切换仅涉及本应用自己的实例。
    private fun refreshMicrophoneMode() {
        handler.removeCallbacks(checkMicMode)
        if (!recording || stopRequested || stopExpiredSession()) return
        lab?.recheck()
        val base = desiredMicrophone()
        val muted = if (Build.VERSION.SDK_INT >= 29) runCatching {
            audioRecord?.activeRecordingConfiguration?.isClientSilenced
        }.getOrNull() else null
        val checkSharing = Build.VERSION.SDK_INT >= 29 && base == CallMicrophone.DAILY &&
            (capturePolicy.sharing || muted == true) && VoiceControlService.isReady() && !audioManager.isMicrophoneMute
        val otherRecordings = if (checkSharing) runCatching { audioManager.activeRecordingConfigurations.size }.getOrNull() else null
        val share = capturePolicy.decide(checkSharing, checkSharing && VoiceControlService.keyboardVisible(),
            muted == true, otherRecordings)
        val desired = if (share) CallMicrophone.SHARED else base
        if (desired != CallMicrophone.DAILY || muted == true) stopLab()
        if (desired == CallMicrophone.YIELD) {
            releaseAndStop("已将麦克风让给通话")
            return
        }
        // 铃声切到接通时可能短暂回报普通模式。
        val wait = callEndDelay.remaining(micProfile, desired, SystemClock.elapsedRealtime())
        if (wait > 0) {
            handler.postDelayed(checkMicMode, wait)
            return
        }
        if (desired != micProfile) {
            val opened = synchronized(this) {
                releaseMicrophone()
                startMicrophone(desired)
            }
            if (!opened) {
                releaseAndStop("系统未允许本次收音")
                return
            }
            if (desired == CallMicrophone.DAILY) restoreBarStatus.run()
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val silenced = runCatching { audioRecord?.activeRecordingConfiguration?.isClientSilenced }.getOrNull()
            if (silenced != null && silenced != callMicSilenced) {
                callMicSilenced = silenced
                DiagnosticsHelper.log("语音控制收音：共享模式=${micProfile == CallMicrophone.SHARED} 系统静音=$silenced")
                if (silenced) VoiceControlService.warnBar("收音已暂停", persistent = true)
                else restoreBarStatus.run()
            }
        }
        if (micProfile == CallMicrophone.SHARED || callMicSilenced == true || removeModeListener == null ||
            (Build.VERSION.SDK_INT >= 29 && recordingChanges == null))
            handler.postDelayed(checkMicMode, 1000L)
    }

    /**
     * 挂载音频前处理效果器：回声消除(AEC) / 噪声抑制(NS) / 自动增益(AGC)。
     *
     * AEC 是「刷抖音时不被视频声音误触发」的关键：它拿系统正在外放的音频作参考信号，
     * 从麦克风输入里减掉——外放声音被消掉，你近讲的人声（直达声）保留。
     * 每个效果器都先 isAvailable 判断（机型能力不同），不可用就跳过，绝不影响录音主链路。
     */
    private fun attachAudioEffects(sessionId: Int) {
        detachAudioEffects()
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(sessionId)?.apply {
                    if (enabled) { aecEffect = this; Log.i(TAG, "AEC 回声消除已启用") }
                    else runCatching { release() }
                }
            } else Log.w(TAG, "AEC 不可用（机型不支持）")
        }
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(sessionId)?.apply {
                    if (enabled) { nsEffect = this; Log.i(TAG, "NS 噪声抑制已启用") }
                    else runCatching { release() }
                }
            } else Log.w(TAG, "NS 不可用（机型不支持）")
        }
        runCatching {
            // v0.54.0 弱声专档（9~10 格）强制开启 AGC：系统层把小声/含糊嗓音拉到正常音量。
            // 机型相关行为：有的厂商不提供/不允许第三方开 AGC——失败时明确记日志（导出反馈可见），
            // 靠弱声档其余参数（低门槛/停顿容忍）兜底；实测不佳就降回 8 格（一行回退）
            val weak = RecognitionSensitivity.weakVoiceMode(
                RecognitionSensitivity.level(applicationContext)
            )
            if (!AutomaticGainControl.isAvailable()) {
                if (weak) Log.w(TAG, "AGC 不可用（机型不提供该效果器），弱声专档靠低门槛+停顿容忍兜底")
                return@runCatching
            }
            AutomaticGainControl.create(sessionId)?.apply {
                if (enabled) {
                    agcEffect = this
                    Log.i(TAG, "AGC 自动增益已启用")
                } else if (weak && runCatching { this.enabled = true }.isSuccess) {
                    agcEffect = this
                    Log.i(TAG, "AGC 自动增益已启用（弱声专档强制开启）")
                } else {
                    if (weak) Log.w(TAG, "AGC 无法开启（弱声专档）：机型不允许，靠低门槛+停顿容忍兜底")
                    runCatching { release() }
                }
            }
        }
    }

    private fun ordinaryMicrophone() = recording && !stopRequested &&
        micProfile == CallMicrophone.DAILY && callMicSilenced != true &&
        !captureArmed && !longPressMode && !dictationMode

    private fun mediaActive() = runCatching { audioManager.isMusicActive }.getOrDefault(true)

    private fun decodeSpeech(rec: OfflineRecognizer, samples: FloatArray): OfflineRecognizerResult {
        val stream = rec.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            rec.decode(stream)
            rec.getResult(stream)
        } finally {
            stream.release()
        }
    }

    private fun endpointPreview(rec: OfflineRecognizer, level: Int): EndpointPreview<OfflineRecognizerResult>? {
        if (!EndpointPreview.enabled(level)) return null
        val early = createVad(EndpointPreview.GAP) ?: return null
        val detector = object : EndpointPreview.Detector {
            override fun accept(frame: FloatArray): EndpointPreview.Segment? {
                early.acceptWaveform(frame)
                if (early.empty()) return null
                val part = early.front()
                early.pop()
                return EndpointPreview.Segment(part.start, part.samples)
            }
            override fun reset() { early.reset(); early.clear() }
            override fun close() = early.release()
        }
        return EndpointPreview(detector, { decodeSpeech(rec, it) }) { ordinaryMicrophone() && !mediaActive() }
    }

    private fun recognitionLoop(loopSession: RecognitionSessionIdentity) {
        val loopGeneration = loopSession.generation
        val v = vad ?: return
        val rec = recognizer ?: return
        val buffer = ShortArray(SoftSpeech.FRAME)
        val slice = FloatArray(SoftSpeech.SLICE)
        val block = FloatArray(SoftSpeech.FRAME)
        var filled = 0
        var requested = 0
        // 一阶高通滤波（IIR）：滤掉 ~100Hz 以下的低频鼓点/轰鸣/空调声，
        // 保留人声共振峰，让 VAD 和识别器少受背景低频干扰。状态跨帧延续。
        val alpha = 0.962f // 截止频率约 100Hz @ 16kHz
        var prevIn = 0f
        var prevOut = 0f
        // 灵敏度软件增益（v0.38.0）：会话开始时读一次，格 5=1.0×（历史零变化）。
        // 增益乘在滤波输入端（滤波器线性，先增益后滤波数学等价），钳制 ±1 防爆音；
        // 胶囊显示独立换算电平，避免高灵敏度时声波一直顶满。
        val level = RecognitionSensitivity.level(applicationContext)
        val gain = RecognitionSensitivity.gain(level)
        val soft = SoftSpeech(gain, RecognitionSensitivity.minSilence(level), true, ::mediaActive)
        val timeline = SpeechWindow()
        val endpoint = EndpointInput(level, ::mediaActive)
        // 只读本机私有目录，不从安装包、导入的设置或网络加载个人声音。
        val references = if (BuildConfig.DEBUG)
            CommandAcoustics.load(File(noBackupFilesDir, CommandAcoustics.FILE_NAME)) else null
        val samplesForTest = TestAudio(applicationContext, level)
        val meter = CapsuleMeter()
        val endpointClock = SpeechAudit.EndpointClock()
        // 只在轻声短句需要补听时创建独立的活动检测器，共用同一份 SenseVoice。
        // 创建识别器写热词时已加载词表，识别线程只读这一份快照。
        val commands = cachedMatcher
        val softVad = lazy(LazyThreadSafetyMode.NONE) { createVad() }
        val primarySpeaking = { v.isSpeechDetected() }
        Log.i(TAG, "识别灵敏度增益：${gain}×")
        // 起音保护（预滚缓冲）已撤（v0.57.7，2026-09-22 用户拍板方案 A）：
        // v0.56.29 的做法是把开闸前 ~0.4s 音频垫回分段开头防起音被吃——但真机使用记录实锤
        // 本机 VAD 吐出的分段已含开头，垫上去 = 开头重叠两遍 → 句句叠词（「向上向上滑」
        // 「二十二十六」，当日会话叠词占比 ~70%），听写原文直接重复落笔。
        // 撤除后：分段回归 VAD 原生行为；起音偶缺由「再说一遍+折叠匹配（collapseDoubled/
        // collapseLeadingRepeat 保留）」兜底；防误退有三道防线（阶梯判别/FUZZY_GUARD/精确红线）。
        // 勿再回加预滚——要治起音先调 VAD 参数，实证后再动。
        var readFailure: String? = null
        var consecutiveEmptyReads = 0
        var previousRecorder: AudioRecord? = null
        val assistantSpeech = LabSpeechEdge()
        val cloud = LabAutoSpeech(this, ready = { source ->
            recording && !isSessionStale(loopGeneration) && audioRecord === source &&
                micProfile == CallMicrophone.DAILY && callMicSilenced != true && !captureArmed &&
                VoiceControlService.shortcuts?.demonstrating != true &&
                sessionTiming?.let { SystemClock.elapsedRealtime() < it.hardDeadlineMs } == true
        }, mode = ::speechAuditMode, dictationUntil = { dictationDeadline })
        var failedReadRecheck = false
        var preview: EndpointPreview<OfflineRecognizerResult>? = null
        try {
            preview = endpointPreview(rec, level)
            while (recording && sessionGeneration == loopGeneration) {
                val now = SystemClock.elapsedRealtime()
                val timing = sessionTiming
                if (timing != null && now >= timing.hardDeadlineMs) {
                    // 最后一刻主线程可能刚接纳新一轮。旧计时不能让收音线程提前退出。
                    if (synchronized(this) { sessionTiming !== timing }) continue
                    handler.post { if (sessionTiming === timing) stopExpiredSession() }
                    break
                }
                val recorder = synchronized(this) { audioRecord }
                if (recorder == null) {
                    if (recording) readFailure = "录音对象意外释放"
                    break
                }
                if (previousRecorder !== recorder) {
                    samplesForTest.close()
                    if (previousRecorder != null) { v.reset(); v.clear() }
                    preview?.reset()
                    endpoint.reset()
                    timeline.reset()
                    soft.reset()
                    meter.reset()
                    endpointClock.reset()
                    assistantSpeech.reset()
                    filled = 0
                    previousRecorder = recorder
                    failedReadRecheck = false
                    prevIn = 0f
                    prevOut = 0f
                    consecutiveEmptyReads = 0
                }
                // 先把主路收音粒度缩到 20ms。通话、听写、录入口令、长按待命与网格保留原断句。
                if (filled == 0) requested = SoftSpeech.readSize(ordinaryMicrophone(), VoiceControlService.isGridShowing())
                val read = try {
                    recorder.read(buffer, filled, requested - filled)
                } catch (e: IllegalStateException) {
                    if (audioRecord !== recorder) continue
                    AudioRecord.ERROR_INVALID_OPERATION
                }
                if (audioRecord !== recorder) continue
                if (read < 0) {
                    filled = 0
                    // 旧录音的读取可能先于通话模式通知失败，给系统一次交接机会。
                    if (!failedReadRecheck && recording) {
                        failedReadRecheck = true
                        handler.post { if (audioRecord === recorder && recording) refreshMicrophoneMode() }
                        Thread.sleep(200L)
                        continue
                    }
                    readFailure = "AudioRecord.read 返回错误 $read"
                    Log.e(TAG, "录音读取失败：$read")
                    break
                }
                if (read == 0) {
                    consecutiveEmptyReads++
                    if (consecutiveEmptyReads >= 10) {
                        readFailure = "连续读取到空音频"
                        Log.e(TAG, "录音连续 10 次返回空音频，结束本次会话")
                        break
                    }
                    Thread.sleep(20L)
                    continue
                }
                consecutiveEmptyReads = 0
                failedReadRecheck = false
                filled += read
                if (filled < requested) continue
                val n = filled
                filled = 0
                val samples = if (n == SoftSpeech.SLICE) slice else block
                var sumSq = 0.0
                for (i in 0 until n) {
                    val x = buffer[i] / 32768f * gain
                    val y = alpha * (prevOut + x - prevIn)
                    prevIn = x
                    prevOut = y
                    samples[i] = y.coerceIn(-1f, 1f)
                    sumSq += samples[i] * samples[i]
                }
                samplesForTest.frame(buffer, samples, micProfile == CallMicrophone.DAILY &&
                    callMicSilenced != true && !stopRequested && recording)
                val rms = kotlin.math.sqrt(sumSq / n).toFloat()
                endpointClock.observe(rms, n)
                val pulse = meter.level(rms, gain, n)
                if (pulse > 0f) VoiceControlService.showVoiceLevel(pulse)
                // VAD 检测语音段（一句话）；检测到完整一段就交给 SenseVoice 整句识别。
                // 每句都新建 stream、用完即释放，没有状态累积，不会越跑越慢。
                // listening() 可能重置流和缓存，只在收音线程调用。派发时核对版本，不再读取可变流。
                val cloudRevision = LabSettings.speechRevision
                val cloudActive = cloud.listening()
                val localCommands = ordinaryMicrophone() && !VoiceControlService.isGridShowing() &&
                    lab?.entered != true && VoiceControlService.shortcuts?.demonstrating != true &&
                    !cloudActive && !cloud.active
                timeline.push(samples, localCommands)
                val detectorFrame = endpoint.detectorFrame(samples, localCommands, rms)
                v.acceptWaveform(detectorFrame)
                val runtime = lab
                val assistantActive = runtime?.entered == true
                val speaking = (assistantActive || cloudActive) && v.isSpeechDetected()
                if (runtime != null && assistantActive) {
                    // 空闲时也记住这句的起音，此后才创建的导航不能被同一句话打断。
                    when (assistantSpeech.frame(runtime.takeIf { it.navigating }, speaking, n)) {
                        LabSpeechEdge.Event.START -> runtime.speechStarted()
                        LabSpeechEdge.Event.ONGOING -> runtime.speechOngoing()
                        LabSpeechEdge.Event.NONE -> Unit
                    }
                } else assistantSpeech.reset()
                if (cloudActive) cloud.frame(recorder, buffer, n, speaking, !v.empty())
                val mainReady = !v.empty()
                preview?.offer(detectorFrame, localCommands && !assistantActive && !cloud.active,
                    mainReady, endpoint, primarySpeaking)
                soft.allowRecovery = localCommands && !cloud.active
                var pending = soft.offer(samples, rms, ordinaryMicrophone(), mainReady, primarySpeaking)
                while (recording && sessionGeneration == loopGeneration && (pending != null || !v.empty())) {
                    val segmentAtMs = SystemClock.elapsedRealtime()
                    val estimatedTailMs = endpointClock.finish()
                    val quiet = pending
                    pending = null
                    val segment = if (v.empty()) null else v.front().also { v.pop() }
                    val primary = segment?.let { endpoint.take(it.start, it.samples) }
                    // 同一段声音已经在云端流中时，不能由轻声补听再独立执行一次。
                    if (primary == null && cloud.active) {
                        preview?.finish(null, null)
                        continue
                    }
                    val recognitionMode = speechAuditMode()
                    // 识别前就固定目标，解码期间如果换页，旧编号不得操作新页面。
                    val heardTargets = VoiceControlService.numberReviewSnapshot()
                    val heardGrid = VoiceControlService.gridSnapshot()
                    val heardPage = VoiceControlService.motionPage()
                    val scene = SpeechScene(heardTargets, heardGrid, heardPage, recentMotion, segmentAtMs,
                        finalReminder = sessionTiming?.canResetAt(segmentAtMs, BuildConfig.DEBUG) == true)
                    val heardFocus = VoiceControlService.labService()?.labFocusEpoch
                    val t0 = System.nanoTime()
                    val ready = preview?.finish(segment?.start, primary)
                    val heard = if (primary == null || primary.isEmpty()) null else ready ?: decodeSpeech(rec, primary)
                    val original = heard?.text.orEmpty()
                    val first = original.replace(" ", "")
                    val cloudTurn = primary != null && cloud.active
                    val rejectLocal = primary != null && recognitionMode != "capture" &&
                        SpeechFiller.reject(first, primary) &&
                        (recognitionMode != "ordinary" || commands?.literal(first) == null)
                    val normalVolume = quiet?.normalVolume == true
                    val review = if (!cloudTurn && !rejectLocal && commands != null && ordinaryMicrophone() &&
                        audioRecord === recorder) scene.review(first, commands, normalVolume) else null
                    val playback = quiet?.playback == true || review != null && mediaActive()
                    val wantsWindow = localCommands && review?.wantsWindow(quiet != null,playback) == true
                    val cue = CommandCue.fromEvent(heard?.event)?.takeIf { review != null &&
                        localCommands && recognitionMode == "ordinary" && segment != null &&
                        primary != null && primary.size <= 2 * SAMPLE_RATE && timeline.owns(segment.start, primary) }
                    val referenceAudio = if (references != null && localCommands && recognitionMode == "ordinary" &&
                        segment != null && primary != null && review?.referenceCandidate(playback) != null &&
                        timeline.owns(segment.start, primary)) primary else null
                    val aligned = if (segment != null && primary != null) timeline.consume(segment.start, primary,
                        wantsWindow, localCommands && !wantsWindow && review?.checkLead(quiet != null,playback) == true,
                        review?.onset(playback), localCommands && review?.checkFragment(quiet != null, playback) == true) else null
                    val vetoOnly = aligned != null && !wantsWindow
                    if (rejectLocal && !cloudTurn) continue
                    // 主路和轻声只选一个结果，在派发前做选择，不能在操作之后重试。
                    var fallbackCheck: SpeechReview.FallbackCheck? = null
                    var reviewedSamples: FloatArray? = null
                    var secondResult: String? = null
                    var quietProof: QuietCommand? = null
                    val decodedAgain = if (review != null && (quiet != null || aligned != null) &&
                        (!playback || localCommands && segment != null && (vetoOnly || review.reviewPlayback()))) {
                        fun decodeQuiet(samples: FloatArray, pad: Int): String? {
                            if (!ordinaryMicrophone() || audioRecord !== recorder ||
                                sessionGeneration != loopGeneration) return null
                            val check = softVad.value ?: return null
                            check.reset()
                            check.clear()
                            check.acceptWaveform(samples)
                            if (!check.isSpeechDetected() || !ordinaryMicrophone() || !playback && mediaActive() ||
                                audioRecord !== recorder || sessionGeneration != loopGeneration) return null
                            reviewedSamples = samples
                            return decodeSpeech(rec, if (pad > 0) samples.copyOf(samples.size + pad) else samples).text
                        }
                        val second = runCatching {
                            // 这段已通过主检测器，且逐个采样比对过。与原补听二选一，不再多听第三遍。
                            if (aligned != null) {
                                reviewedSamples = aligned
                                decodeSpeech(rec, aligned).text.replace(" ", "")
                            } else quiet?.let {
                                review.inspect(it, primary?.size ?: 0, ::decodeQuiet).also { r ->
                                    quietProof = r.proof
                                }.text
                            }
                        }.getOrNull()
                        secondResult = second
                        val choice = when {
                            second == null -> SpeechReview.Choice.ORIGINAL
                            quietProof != null -> SpeechReview.Choice.REVIEW
                            vetoOnly -> review.vetoOnly(second)
                            else -> review.chooseDecoded(second, aligned != null, playback)
                        }
                        when (choice) {
                            SpeechReview.Choice.SKIP -> {
                                DiagnosticsHelper.log("两次识别的操作目标不一致，未执行")
                                continue
                            }
                            SpeechReview.Choice.ORIGINAL -> {
                                if (!vetoOnly) fallbackCheck = review.fallbackCheck(second)
                                null
                            }
                            SpeechReview.Choice.REVIEW -> second
                        }
                    } else null
                    val personal = if (decodedAgain == null && referenceAudio != null)
                        review?.verifyReference(references, referenceAudio, playback, secondResult) else null
                    val acoustic = if (decodedAgain == null && personal == null && cue != null)
                        review?.acoustic(cue, secondResult, playback) else null
                    if (personal != null || acoustic != null) {
                        reviewedSamples = primary
                        fallbackCheck = null
                    }
                    val recovered = decodedAgain ?: personal?.phrase ?: acoustic
                    val text = if (rejectLocal) "" else recovered ?: original
                    val seg = (if (recovered != null) reviewedSamples else primary) ?: continue
                    val asrMs = (System.nanoTime() - t0) / 1_000_000L
                    if (!recording) break
                    if (cloudTurn || text.isNotBlank()) {
                        val clean = text.replace(" ", "")
                        if (sessionGeneration != loopGeneration) break
                        val utteranceId = loopSession.utteranceId(++utteranceSeq)
                        val numberRequest = NumberReviewContext.Request(utteranceId, loopGeneration, heardTargets)
                        // 二审在识别线程运行，结果与本句一起送主线程，避免卡住 UI 或串到下一句。
                        // 门控（2026-09-30 M3 统一入口）：增强关闭/听写内容/说法录入/长按待命
                        // 不请求——这些模式永远不会走到音量采纳分支，白等最多 2.5s IPC 无意义。
                        // 2026-09-30 162 轮复核修复①：退出语义保护——普通模式下含「退出」的句子
                        // **在请求前**跳过一切二审（m6Gate 此前对所有非空句为 true，导致原本
                        // 不含音/声/量的退出句也要等 IPC，故障时可到超时）；长按待命的「退出只退
                        // 待命」优先级在 onRecognized 内部（longPressMode 分支先于红线），此处
                        // longPressMode 已被两门控排除，不改变该语义。
                        // 2026-09-30 P1（Astra 复核）：M6 全类 shadow 独立门控；162 轮复核②：
                        // volGate=false 时 shadow 专用结果**不得携带 inc/dec**（旧音量采纳资格
                        // 与 shadow 结果显式隔离——本句无旧二审资格，二分类输出只作观察）
                        val enhancedAtRecognition = AudioDecision.isEnabled(applicationContext)

                        val reviewPlan = AudioReviewRequest.plan(clean,
                            enhancedAtRecognition, m6ShadowEnabled,
                            dictationMode, captureArmed, longPressMode)
                        val volGate = reviewPlan.volume
                        val reviewStart = SystemClock.elapsedRealtime()
                        val decision = reviewPlan.execute { decideRemote(audioDecisionSession, seg) }
                        val reviewWaitMs = SystemClock.elapsedRealtime() - reviewStart
                        // 资格隔离：本句无旧音量二审资格（volGate=false）时，即使远程返回了
                        // inc/dec（shadow 路径顺带算出的二分类输出），也剥离其采纳资格——
                        // dispatchMatched 的音量分支只应消费有资格句的判决
                        val loggedText = if (assistantActive || LabPolicy.request(clean) != null) "助手话语" else clean
                        if (decision != null) {
                            Log.i(TAG, "AUDIO_DECISION [$utteranceId] 候选原文=[$loggedText] 判决=${decision.decision} conf=${decision.confidence} latency=${decision.latencyMs}ms fallback=${decision.fallbackReason} volQualified=$volGate")
                            DiagnosticsHelper.log("二审候选[$utteranceId]：[$loggedText] → ${decision.decision ?: "回退:${decision.fallbackReason}"} conf=${decision.confidence} ${decision.latencyMs}ms volQ=$volGate")
                            DiagnosticsHelper.log("耗时[$utteranceId] asr=${asrMs}ms 二审=${decision.latencyMs}ms")
                        } else if (asrMs > 1500L) {
                            // M4 耗时观测：仅慢句留痕（诊断缓冲有限，正常句不刷屏）
                            DiagnosticsHelper.log("耗时[$utteranceId] asr=${asrMs}ms（慢）")
                        }
                        // M6 shadow 提案（2026-09-30 D）：只算提案不改变动作——绝不参与
                        // dispatch/lastMatch；诊断与使用记录留痕供后续离线对照（任务书 §D3）
                        decision?.m6Top?.let { top ->
                            val t = top.joinToString(" ") { "${it.first}:${"%.3f".format(it.second)}" }
                            DiagnosticsHelper.log("M6候选[$utteranceId]: [$loggedText] $t（待旧链路由）")
                            Log.i(TAG, "M6_SHADOW [$utteranceId] [$loggedText] $t")
                        }
                        decision?.cursorTop?.let { top ->
                            DiagnosticsHelper.log("光标候选[$utteranceId]: [$loggedText] $top head=${decision.cursorHeadUs}us（待旧链与焦点检查）")
                        }
                        val auditCapture = SpeechAudit.Capture(audioDurationMs = seg.size * 1000L / SAMPLE_RATE,
                            estimatedTailMs = estimatedTailMs, segmentAtMs = segmentAtMs,
                            endpointAdjusted = if (BuildConfig.DEBUG && segment != null)
                                endpoint.adjustedSince(segment.start) else null,
                            previewReused = if (BuildConfig.DEBUG && segment != null) ready != null else null,
                            asrMs = asrMs, volumeRequested = reviewPlan.volume, m6Requested = reviewPlan.m6,
                            reviewWaitMs = reviewWaitMs, queuedAtMs = SystemClock.elapsedRealtime(),
                            enhancedAtRecognition = enhancedAtRecognition, modeAtRecognition = recognitionMode,
                            playbackRules = playback.takeIf { BuildConfig.DEBUG && review != null },
                            primaryRechecked = (aligned != null && reviewedSamples === aligned)
                                .takeIf { BuildConfig.DEBUG && review != null },
                            recheckUsed = (recovered != null).takeIf { BuildConfig.DEBUG && review != null },
                            originalHearing = quietProof?.original ?: first.takeIf { recovered != null && it.isNotBlank() },
                            referenceUsed = personal != null)
                        if (cloudTurn) {
                            // 本机解码只作保底。云端和本机共用原口令、编号、网格及听写的唯一入口。
                            cloud.accept(text) dispatch@{ selected, editor ->
                                if (audioRecord !== recorder || !isSessionCurrent(loopGeneration)) return@dispatch
                                val word = selected.replace(" ", "")
                                if (word.isBlank()) return@dispatch
                                val exit = word.contains(CMD_EXIT)
                                if (!exit && (recognitionMode != speechAuditMode() ||
                                    heardGrid !== VoiceControlService.gridSnapshot() ||
                                    heardPage !== VoiceControlService.motionPage() ||
                                    heardTargets != VoiceControlService.numberReviewSnapshot())) return@dispatch
                                if (primary != null && SpeechFiller.reject(word,primary)) return@dispatch
                                val same = word == clean
                                onRecognized(word, if (same) decision else null, utteranceId, numberRequest,
                                    auditCapture.copy(asrMs = SystemClock.elapsedRealtime() - segmentAtMs,
                                        queuedAtMs = SystemClock.elapsedRealtime()), rawText = selected,
                                    heardPage = heardPage, labEditor = editor, heardFocus = heardFocus)
                            }
                            continue
                        }
                        handler.post {
                            if (audioRecord !== recorder) return@post
                            val currentGrid = VoiceControlService.gridSnapshot()
                            if (heardGrid !== currentGrid && recognitionMode == "ordinary" && speechAuditMode() == "ordinary" &&
                                GridNumberRouting.staleTarget(clean, heardGrid, currentGrid, currentMatcher())) {
                                DiagnosticsHelper.log("网格已改变，忽略旧目标")
                                return@post
                            }
                            val prefixEdit = recovered != null && review?.onset(playback) == SpeechReview.Onset.EDIT_PREFIX
                            val focusedEdit = recovered != null &&
                                (prefixEdit || currentMatcher().literal(clean)?.action in reviewedEdits)
                            if (recovered != null) {
                                if (!ordinaryMicrophone() || mediaActive() != playback || sessionGeneration != loopGeneration) return@post
                                // 所有操作，包括屏幕同名文字优先的回退，都必须先通过本句的页面校验。
                                if (cloudRevision != LabSettings.speechRevision ||
                                    !scene.permits(clean, currentGrid, VoiceControlService.numberReviewSnapshot(),
                                        VoiceControlService.motionPage(), utteranceId == "$sessionTag-u$utteranceSeq",
                                        SystemClock.elapsedRealtime(), recentMotion,
                                        (lastAction as? LastAction.Command)?.action, repeatTask != null)) return@post
                                val confirmation = scene.review(first, currentMatcher(), normalVolume)
                                val quietTarget = quietProof
                                if (quietTarget != null || personal != null || acoustic != null) {
                                    if (speechAuditMode() != "ordinary" || lab?.entered == true || cloudActive ||
                                        VoiceControlService.shortcuts?.demonstrating == true || heardPage == null ||
                                        currentGrid != null || utteranceId != "$sessionTag-u$utteranceSeq") return@post
                                }
                                if (quietTarget != null) {
                                    if (playback || !quietTarget.stillValid(currentMatcher(),
                                            VoiceControlService::noVisibleTextConflict)) return@post
                                } else if (personal != null || acoustic != null) {
                                    if (personal != null && confirmation.referenceCandidate(playback) != personal) return@post
                                    if (acoustic != null && confirmation.acoustic(cue, secondResult, playback) != acoustic) return@post
                                    if ((acoustic != null || personal == CommandAcoustics.Word.DOUBLE || focusedEdit) &&
                                        !VoiceControlService.noVisibleTextConflict(first)) {
                                        onRecognized(first, decision, utteranceId, numberRequest,
                                            auditCapture.copy(originalHearing = null, referenceUsed = false, recheckUsed = false),
                                            heardPage = heardPage, heardFocus = heardFocus)
                                        return@post
                                    }
                                } else if (!confirmation.needed() || confirmation.chooseDecoded(clean, aligned != null,
                                        playback) != SpeechReview.Choice.REVIEW) return@post
                                if (focusedEdit && !VoiceControlService.hasFocusedEditableForCursor()) return@post
                                if (clean == "重置" &&
                                    sessionTiming?.canResetAt(SystemClock.elapsedRealtime(), BuildConfig.DEBUG) != true) return@post
                                if (focusedEdit &&
                                    (heardFocus == null || heardFocus != VoiceControlService.labService()?.labFocusEpoch ||
                                        utteranceId != "$sessionTag-u$utteranceSeq" || assistantActive || lab?.entered == true)) return@post
                                DiagnosticsHelper.log("短句补识：${auditCapture.audioDurationMs}ms")
                            }
                            onRecognized(clean, decision, utteranceId, numberRequest, auditCapture,
                                rawText = text, fallbackCheck = fallbackCheck, heardPage = heardPage,
                                heardFocus = heardFocus, focusedEdit = focusedEdit)
                        }
                    }
                }
                if (cloud.active) cloud.tick(n, v.isSpeechDetected())
            }
        } catch (e: Exception) {
            Log.e(TAG, "识别循环异常", e)
            if (recording) readFailure = "识别循环异常 ${e.javaClass.simpleName}"
        } finally {
            preview?.let {
                it.close()
                if (it.started > 0 && applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
                    Log.i(TAG, "句尾提前识别 本次提交=${it.started} 完整匹配=${it.reused}")
            }
            samplesForTest.close()
            cloud.close()
            soft.reset()
            timeline.reset()
            if (softVad.isInitialized()) runCatching { softVad.value?.release() }
            val failure = readFailure
            if (failure != null && recording && sessionGeneration == loopGeneration) {
                DiagnosticsHelper.log("录音链路中断：$failure；停止会话并释放麦克风")
                handler.post {
                    if (sessionGeneration != loopGeneration) return@post
                    if (recording) releaseAndStop(failure)
                }
            }
        }
    }

    private fun onRecognized(text: String, decision: AudioDecisionOutcome? = null, utteranceId: String = "",
                             numberRequest: NumberReviewContext.Request? = null,
                             auditCapture: SpeechAudit.Capture? = null, rawText: String = text,
                             fallbackCheck: SpeechReview.FallbackCheck? = null, heardPage: Any? = null,
                             labEditor: VoiceControlService.LabEditor? = null, heardFocus: Long? = null,
                             focusedEdit: Boolean = false) {
        // 会话已结束（看门狗/静音/退出已释放）→ 忽略识别线程队列里残留的结果，避免退出后还触发动作
        if (!recording) return
        if (numberRequest != null && numberRequest.generation != sessionGeneration) return
        if (stopExpiredSession()) return
        // 只接真实口述，先于小助手与屏幕同名按钮。听写、长按、录入口令均保留各自的原义。
        if (BuildConfig.DEBUG && !stopRequested && numberRequest != null && auditCapture != null &&
            text.startsWith("重置") && resetRound(text, auditCapture, utteranceId)) return
        var operation = text
        if (numberRequest != null && auditCapture?.modeAtRecognition == "ordinary" &&
            runCatching { labCommand(text,heardPage,heardFocus) { operation = it } }.getOrElse {
                stopLab()
                VoiceControlService.updateBar("实验室已停止")
                true
            }) return
        SessionState.lastText = text
        // 自定义说法录入（v0.39.0）：第一句原文到手立即还麦，绑定页轮询取走确认绑定
        if (captureArmed) {
            captureArmed = false
            lastCaptured = text
            Log.i(TAG, "CAPTURE 说法已捕获：[$text]")
            VoiceControlService.updateBar("请确认口令")
            releaseAndStop("说法录入完成")
            return
        }
        currentAudioDecision = decision
        currentNumberRequest = numberRequest
        currentDecisionDisposition = null
        currentDecisionLabel = null
        // 诊断失败不能改变执行；既不新增模型请求，也不按模型分数制造“正确答案”。
        currentSpeechAudit = if (utteranceId.isBlank()) null else runCatching {
            val liveSnapshot = VoiceControlService.numberReviewSnapshot()
            SpeechAudit.Recorder(utteranceId, SpeechAudit.Context(speechAuditMode(), AudioDecision.isEnabled(this),
                m6ShadowEnabled, sessionGeneration, "$sessionTag-u$utteranceSeq",
                VoiceControlService.isLabelsVisible(), VoiceControlService.isGridShowing(), liveSnapshot?.targets?.size,
                SpeechAudit.snapshotToken(numberRequest?.snapshot), SpeechAudit.snapshotToken(liveSnapshot)),
                auditCapture ?: SpeechAudit.Capture(source = "synthetic_injection"), decision,
                speechAssetFingerprint, SystemClock.elapsedRealtime())
        }.getOrNull()
        UsageLog.batchUpdates {
            try { handleRecognized(operation, utteranceId, rawText, auditCapture?.modeAtRecognition,
                fallbackCheck, labEditor, focusedEdit, heardFocus, auditCapture?.originalHearing) } finally {
                if (decision != null) {
                    val disposition = currentDecisionDisposition ?: "本句未采纳声音改判或救回"
                    val label = currentDecisionLabel ?: "未参与"
                    // 全局lastMatch可能还是上一句话；账目只取本句，不能拿旧结果充当新句结果。
                    val ownResult = if (utteranceId.isNotBlank()) UsageLog.all().lastOrNull { it.uid == utteranceId }?.text
                        else SessionState.lastMatch
                    val finalResult = ownResult?.takeIf { it.isNotBlank() } ?: "本句未记录动作结果"
                    UsageLog.attachAudioDecision(
                        utteranceId, text, label,
                        "音量判决=${decision.decision ?: "回退:${decision.fallbackReason ?: "未判定"}"}; " +
                            "置信度=${decision.confidence?.let { "%.3f".format(java.util.Locale.US, it) } ?: "无"}; " +
                            "耗时=${decision.latencyMs}ms(encoder=${decision.encoderMs}ms, head=${decision.headMs}ms); " +
                            "M6候选=${decision.m6Top}; 数字候选=${decision.numTop}; 分段数字候选=${decision.numSegmentTop}; 分段头=${decision.numSegmentHeadUs}us; 4/10候选=${decision.numPairTop}; 4/10头=${decision.numPairHeadUs}us; 光标候选=${decision.cursorTop}; 光标头=${decision.cursorHeadUs}us; " +
                            "$disposition; 结果=$finalResult"
                    )
                }
                runCatching {
                    currentSpeechAudit?.let { UsageLog.attachSpeechAudit(utteranceId, it.json(currentDecisionDisposition)) }
                }.onFailure { Log.w(TAG, "本句诊断记录失败，不影响识别", it) }
                currentSpeechAudit = null
                currentAudioDecision = null
                currentNumberRequest = null
                currentDecisionDisposition = null
                currentDecisionLabel = null
            }
        }
        // 2026-10-03：单句反馈留在胶囊/记录，不再推进主页完成态或安排1.2秒回切。
    }

    private fun handleRecognized(text: String, utteranceId: String, rawText: String, heardMode: String?,
                                 fallbackCheck: SpeechReview.FallbackCheck?, labEditor: VoiceControlService.LabEditor?,
                                 focusedEdit: Boolean, heardFocus: Long?, originalHearing: String?) {
        // 新一句可能直接进听写、文字点击或快捷操作，未必经过固定动作分发。
        VoiceControlService.cancelSwipeCheck()
        Log.i(TAG, "识别结果[$utteranceId]: $text")
        // Give the recorder its controls before dictation, long press and ordinary command routing.
        val recorder = VoiceControlService.shortcuts
        if (recorder != null && (text != "退出精准手势" || recorder.inPrecision) &&
            RecorderControl.consume(text, recorder.demonstrating) { control ->
                UsageLog.appendHeard(text, utteranceId)
                val message = recorder.control(control)
                VoiceControlService.updateBar(message)
                SessionState.lastMatch = message
            }) return
        val dictation = if (dictationMode && !longPressMode) CommandRouting.planDictationContent(text) else null
        val textEdit = when {
            longPressMode -> null
            dictation == null -> CommandRouting.planTextEdit(text)
            dictation is CommandRouting.DictationContentDecision.ApplyTextEdit -> dictation.edit
            else -> null
        }
        if (textEdit != CommandRouting.Decision.IgnoreCursorMove)
            updateNotification(if (dictation != null) "听写中" else "你说：${FeedbackText.plain(text).take(15)}")
        // 使用记录（v0.57.0）：每句识别原文先落一条，本句后续 lastMatch 赋值自动关联同条；
        // 补听选了另一条操作时，也保留主识别原文，便于逐句对照。
        // v0.58：带 utteranceId 关联（同文本连说两遍不再串条目）
        UsageLog.appendHeard(originalHearing ?: text, utteranceId)

        // 长按待命模式优先：数字→长按编号 / 中间→长按屏幕 / 退出→取消长按（不结束会话）
        if (longPressMode) {
            handleLongPressMode(text)
            return
        }

        // 安全红线 1：原文直接含「退出」→ 无条件释放，不依赖匹配层
        if (text.contains(CMD_EXIT)) {
            releaseAndStop("识别到「退出」")
            return
        }

        // 超出范围的移动不落笔，不进入普通命令兜底，也不打断已经武装的听写。
        if (textEdit == CommandRouting.Decision.IgnoreCursorMove) {
            currentSpeechAudit?.planned(CommandRouting.Decision.IgnoreCursorMove)
            return
        }
        // 数量不合法时保留本次听写，便于直接重说。识别期间换过输入框也不追到新框去改。
        if (textEdit == CommandRouting.Decision.InvalidDeletion) {
            currentSpeechAudit?.planned(textEdit)
            executeTextEdit(textEdit)
            return
        }
        if ((textEdit is CommandRouting.Decision.DeleteCharacters || textEdit is CommandRouting.Decision.Replace) &&
            heardFocus != null && heardFocus != VoiceControlService.labService()?.labFocusEpoch) {
            currentSpeechAudit?.rejected("editor_changed")
            VoiceControlService.warnBar(FeedbackText.EDITOR_CHANGED)
            SessionState.lastMatch = "→ ${FeedbackText.EDITOR_CHANGED}（未修改）"
            return
        }

        // 听写模式（v0.40.0）：本句为听写内容——写进输入框后自动回到普通命令聆听。
        // 普通内容直接落笔；完整编辑口令走同一个编辑执行器。
        // 意图分类已提取到 CommandRouting.planDictationContent（2026-09-29 收尾项3，纯函数）；
        // 此处只保留执行与文案。
        if (dictation != null) {
            val armedEditor = keyboardTarget
            keyboardTarget = null
            handler.removeCallbacks(dictationTimeoutRunnable)
            dictationMode = false
            when (dictation) {
                is CommandRouting.DictationContentDecision.CancelDictation -> {
                    VoiceControlService.updateBar("已取消")
                    SessionState.lastMatch = "→ 已取消输入"
                    return
                }
                is CommandRouting.DictationContentDecision.ContinueDictation -> {
                    // v0.56.30：内容句说了「输入」→ 几乎总是想继续听写（而非打字面词）——
                    // 重新武装听写，不打字面
                    keyboardTarget = armedEditor
                    dictationMode = true
                    handler.removeCallbacks(dictationTimeoutRunnable)
                    handler.postDelayed(dictationTimeoutRunnable, 12_000L)
                    VoiceControlService.setBarStatus("听写中")
                    SessionState.lastMatch = "→ 继续听写"
                    return
                }
                is CommandRouting.DictationContentDecision.EditInDictation -> {
                    // v0.56.25 连环坑：内容句恰好是文字编辑命令（删除/清空/光标移动）→ 按编辑执行，
                    // 不作为文字落笔。此处只报文案；**执行走下方正常命令链**（strict 必中该编辑词）——
                    // 保持既有 fall-through 语义，勿加 return
                    VoiceControlService.updateBar(dictation.word)
                    SessionState.lastMatch = "→ 听写中执行编辑：${dictation.word}"
                }
                is CommandRouting.DictationContentDecision.ApplyTextEdit -> {
                    currentSpeechAudit?.planned(dictation.edit)
                    executeTextEdit(dictation.edit)
                    return
                }
                is CommandRouting.DictationContentDecision.InsertText -> {
                    // 落笔前补正明确的新词别名，个人词典的词条优先。
                    val input = DictationTerms.preserveWordSpacing(rawText)
                    val personalWords = CustomVocab.all(applicationContext)
                    val personalText = CustomVocab.correctText(input, personalWords)
                    val corrected = dictationTerms?.correct(personalText, personalWords) ?: personalText
                    if (corrected != input) Log.i(TAG, "听写已使用词典纠错")
                    val editor = armedEditor
                    val ok = when {
                        labEditor != null -> VoiceControlService.labService()?.labInsert(labEditor,corrected) == true
                        editor != null -> VoiceControlService.insertWithKeyboard(editor,corrected)
                        else -> VoiceControlService.textInsert(corrected)
                    }
                    val status = when {
                        !ok -> "未找到输入框"
                        editor != null -> "已提交至输入框"
                        else -> "已输入"
                    }
                    if (ok) VoiceControlService.updateBar(if (editor != null) "已提交" else "已输入")
                    else VoiceControlService.warnBar(status)
                    SessionState.lastMatch = if (ok) "→ $status「$corrected」" else "→ $status"
                    if (ok) {
                        noteUserActionDispatched()   // 输入框内容已变，旧重复的点击目标可能失效
                        lastInsertAt = SystemClock.elapsedRealtime()
                        vibrateFeedback()
                    }
                    return
                }
            }
        }

        // 纯语气词：静默忽略，横条保持当前状态继续聆听（商用原则：不把误识别展示给用户）
        // 在听写内容处理之后、普通命令及文字点击之前，阻止退役说法走任何点击兜底。
        if (CommandMatcher.isRetiredTapAlias(text)) {
            Log.i(TAG, "忽略已停用的点击说法")
            return
        }
        if (text in NOISE_WORDS || SpeechFiller.onlyFillers(text) && currentMatcher().literal(text) == null) {
            Log.i(TAG, "忽略语气词: [$text]")
            return
        }
        if (dictation == null && handleShortcut(text, ShortcutWords.ordinary(heardMode, speechAuditMode()))) return

        // 整句「点击屏幕」= 轻点屏幕中心（v0.57.2 用户拍板）。**不入词表别名**：
        // contains 双向规则会让 VAD 断句截出的「点击」二字（「点击屏幕」的前缀子串）误触轻点，
        // 也会劫持「点击X」文字点击；这里只认整句等值，多说一个字都不触发（用户拍板：宁严勿误）
        if (text.trim() == "点击屏幕") {
            Log.i(TAG, "整句点击屏幕直通: -> 轻点")
            dispatchMatched(CommandMatcher.Match("tap", "tap", "basic_navigation", "轻点", "exact"))
            return
        }

        // 「继续」只在分段提醒窗口内接受。无论何时确认，最后截止都由会话开始时间计算。
        if (textEdit == null && text.contains(CMD_CONTINUE)) {
            handleExtendSession()
            return
        }

        // 听写触发（v0.40.0「输入/听写」；v0.55.12 扩容触发词+短句拼音容错，见 DictationTriggers）：
        // 下一句识别原文直接写入输入框（小米式短听写）。
        // v0.57.12 在册命令优先（用户拍板「删除是正式命令，绝不能因近音被听写抢走」）：
        // 整词精确命中词表命令的句子永远按命令走，不进听写考场——容差边界再怎么调都不可能
        // 劫持正式命令（v0.57.10「删除」踩线反例治本）。注意只认 exact：contains 不算
        // （「输入」被「清空输入」contains 命中，但不能因此拦掉真听写）。
        // 综合判定已提取为 shouldArmDictation（2026-09-29 收尾项3，纯函数）。
        // v0.57.10 输入框在场前置（用户拍板「识别到对话框才能说打字」）：无「可见可交互」输入框时
        // **整句静默**——实测「输入」会掉进 contains 反向匹配被「清空输入」劫持、
        // 执行失败报「未找到输入框」；无框页面说触发词没有任何合理意图。
        if (shouldArmDictation(text, currentMatcher())) {
            armDictation()
            return
        }

        // ===== 统一判断入口（2026-09-29 全指令收敛轮）=====
        // 候选+参数+当前模式/页面条件+歧义全部在 CommandRouting.planCommand 一处判定——
        // 生产与离线回归（ProductionRoutingCorpusTest/ParameterRecoveryTest 等用例）调用
        // 同一函数，不存在只供测试的第二套路由。此处只保留执行调度与用户反馈；
        // 改判定次序必须改 planCommand 并跑全量语料回归。
        val planCtx = CommandRouting.UtteranceContext(
            gridShowing = VoiceControlService.isGridShowing(),
            labelsVisible = VoiceControlService.isLabelsVisible(),
            lastActionPresent = lastAction != null,
            visibleLabelCount = if (VoiceControlService.isLabelsVisible())
                VoiceControlService.visibleLabelCount() else null,
            gridCellCount = VoiceControlService.gridCellCount(),
            sliderNumbers = VoiceControlService.numberReviewSnapshot()?.sliderNumbers.orEmpty(),
        )
        val plan = textEdit ?: CommandRouting.planCommand(text, planCtx, currentMatcher())
        currentSpeechAudit?.planned(plan)
        if (plan is CommandRouting.Decision.TapNumber && plan.restored ||
            plan is CommandRouting.Decision.LongPressNumber && plan.restored) {
            val reason = NumberReviewContext.targetRejection(currentNumberRequest,
                NumberReviewContext.Live("$sessionTag-u$utteranceSeq", sessionGeneration, false,
                    recording && !stopRequested, heardMode == "ordinary" && speechAuditMode() == "ordinary",
                    VoiceControlService.numberReviewSnapshot()))
            if (reason != null) {
                currentSpeechAudit?.rejected(reason)
                return
            }
        }
        when (plan) {
            CommandRouting.Decision.IgnoreNumber -> currentSpeechAudit?.ignored("unconfirmed_number")
            is CommandRouting.Decision.TextEdit -> executeTextEdit(plan)
            is CommandRouting.Decision.Repeat -> {
                if (plan.recovered) {
                    DiagnosticsHelper.log("重复恢复[$utteranceId]: $text -> ${plan.times} 次; 编号=${planCtx.labelsVisible}, 网格=${planCtx.gridShowing}")
                }
                handleRepeat(plan.times, utteranceId)
            }
            is CommandRouting.Decision.GridLongPress -> {
                val ok = VoiceControlService.longPressGridCell(plan.cell)
                currentSpeechAudit?.dispatched(SpeechAudit.Route.from(plan), ok)
                if (ok) {
                    noteUserActionDispatched()   // 新命令取消旧重复（防旧点击在新页面继续执行）
                    VoiceControlService.lastGridTapPoint?.let { p ->
                        lastAction = LastAction.LongPressPoint(p.first, p.second)
                    }
                }
                if (ok) VoiceControlService.updateBar("长按 ${plan.cell}")
                SessionState.lastMatch = FeedbackText.outcome("长按第 ${plan.cell} 格", ok)
            }
            is CommandRouting.Decision.GridTapCell -> {
                if (plan.restored) {
                    DiagnosticsHelper.log("编号恢复[$utteranceId]: $text -> 第 ${plan.cell} 格（网格范围=${planCtx.gridCellCount}）")
                }
                val note = if (plan.restored) "（编号校正）" else ""
                val ok = VoiceControlService.tapGridCell(plan.cell)
                currentSpeechAudit?.dispatched(SpeechAudit.Route.from(plan), ok)
                if (ok) {
                    noteUserActionDispatched()
                    // 记住网格点击的落点，「重复一次」可在同一位置再点（用户明确指令，非自动重试）
                    VoiceControlService.lastGridTapPoint?.let { p ->
                        lastAction = LastAction.TapPoint(p.first, p.second)
                    }
                }
                if (ok) VoiceControlService.updateBar("点击 ${plan.cell}")
                else VoiceControlService.warnBar("第 ${plan.cell} 格未执行")
                SessionState.lastMatch = FeedbackText.outcome("点击第 ${plan.cell} 格", ok, note)
            }
            is CommandRouting.Decision.AdjustSlider -> adjustSlider(plan)
            CommandRouting.Decision.IgnoreAdjustment -> {
                currentSpeechAudit?.ignored("incomplete_adjustment")
                if (planCtx.sliderNumbers.isNotEmpty()) {
                    VoiceControlService.updateBar("请在「增加」或「降低」后说出编号")
                }
            }
            is CommandRouting.Decision.LayoutGrid -> {
                val shape = VoiceControlService.layoutGrid(plan.request)
                val message = when {
                    shape != null -> "${shape.columns} 列 × ${shape.rows} 行（共 ${shape.count} 格）"
                    !VoiceControlService.isReady() -> "无障碍服务未连接"
                    plan.request.resolve(VoiceGrid.DEFAULT, false) == null -> "请指定网格行列数\n最多 ${VoiceGrid.MAX_CELLS} 格"
                    else -> "网格未能显示"
                }
                if (shape != null) {
                    noteUserActionDispatched()
                    lastAction = null
                }
                VoiceControlService.updateBar(if (shape != null) "${shape.count} 格" else message)
                SessionState.lastMatch = "→ $message"
            }
            CommandRouting.Decision.IgnoreGridNumber -> {
                currentSpeechAudit?.ignored("incomplete_grid_command")
                VoiceControlService.updateBar(FeedbackText.GRID_EXAMPLE)
                SessionState.lastMatch = "→ 网格口令不明确（未执行）"
            }
            is CommandRouting.Decision.GridZoom -> {
                val ok = VoiceControlService.zoomGrid(plan.cell)
                currentSpeechAudit?.dispatched(SpeechAudit.Route.from(plan), ok)
                if (ok) {
                    noteUserActionDispatched()
                    lastAction = null // 缩放后不能重复上一层的点击或重新打开全屏网格。
                }
                val message = FeedbackText.gridZoom(plan.cell, planCtx.gridCellCount, planCtx.gridShowing,
                    VoiceControlService.gridAtMinimum(), ok)
                VoiceControlService.updateBar(message)
                SessionState.lastMatch = "→ " + if (ok) "已细分第 ${plan.cell} 格" else message.substringBefore('\n')
            }
            is CommandRouting.Decision.TapNumber -> {
                if (plan.restored) {
                    DiagnosticsHelper.log("编号恢复[$utteranceId]: $text -> 编号 ${plan.number}（范围=${planCtx.visibleLabelCount}）")
                }
                var note = if (plan.restored) "（编号校正）" else ""
                // 数字复核（nn 轮 2026-09-30 路径①）：文字选到了存在但错误的编号时，在首次
                // tapLabel 之前用数字头纠正（独立验收 7 纠正/0 误伤/0 负例触发/0 新增错误执行）。
                // 2026-10-01：4/10/other专用头仅补旧数字头弃权，≥.995且领先≥.99才改号。
                // 冻结新验收新增1个原音/条件的4→10救回、0新增改错；尚不是用户真人效果证明。
                // 失败/未加载/低分→保持文字编号（回退语义）；失败后不补点（幂等红线）。
                val result = numberTapDispatcher.dispatch(plan.number, text, currentAudioDecision?.numTop, currentNumberRequest,
                    NumberReviewContext.Live("$sessionTag-u$utteranceSeq", sessionGeneration,
                        AudioDecision.isEnabled(this), recording && !stopRequested,
                        !dictationMode && !captureArmed && !longPressMode,
                        VoiceControlService.numberReviewSnapshot()), pairAudio = currentAudioDecision?.numPairTop,
                    confirmation = currentAudioDecision?.numSegmentTop,
                    tap = VoiceControlService::tapLabel)
                if (!result.attempted) {
                    currentSpeechAudit?.rejected(result.rejection ?: "number_not_attempted")
                    return
                }
                currentSpeechAudit?.dispatched(SpeechAudit.Route("tap_number", result.number), result.dispatched, result.rejection)
                val tapTarget = result.number
                result.correction?.let { correction ->
                    note = "（编号复核：${correction.fromNumber}→${correction.toNumber}）"
                    currentDecisionLabel = "已修改为点击编号 ${correction.toNumber}"
                    currentDecisionDisposition = "数字改号：${correction.fromNumber}→${correction.toNumber}"
                    DiagnosticsHelper.log("数字复核[$utteranceId]: $text ${correction.fromNumber}→${correction.toNumber}")
                }
                result.rejection?.let { DiagnosticsHelper.log("数字复核拒绝[$utteranceId]: $it") }
                if (result.correction == null && result.rejection?.startsWith("number_") == true) {
                    currentDecisionLabel = "复核未确认（保留编号 $tapTarget）"
                    currentDecisionDisposition = "数字改号未采用：${result.rejection}；实际编号=$tapTarget"
                }
                val ok = result.dispatched
                if (ok) {
                    noteUserActionDispatched()
                    lastAction = LastAction.TapLabel(tapTarget)
                }
                if (ok) VoiceControlService.updateBar("点击 $tapTarget")
                else VoiceControlService.warnBar("编号 $tapTarget 未执行")
                SessionState.lastMatch = FeedbackText.outcome("点击编号 $tapTarget", ok, note)
            }
            is CommandRouting.Decision.LongPressNumber -> {
                // 2026-09-30：doLongPressLabel 已同步化（越界/无窗口同步返回 false），
                // 失败反馈对齐编号点击口径（未执行），不再显示「识别原文」误导；
                // 成功后登记长按点位为「上一个动作」——否则「重复一次」会误放更早的动作
                val ok = VoiceControlService.longPressLabel(plan.number)
                if (ok) {
                    noteUserActionDispatched()
                    VoiceControlService.lastLongPressPoint?.let { p ->
                        lastAction = LastAction.LongPressPoint(p.first, p.second)
                    }
                }
                if (ok) VoiceControlService.updateBar("长按 ${plan.number}")
                else VoiceControlService.warnBar("编号 ${plan.number} 未执行")
                SessionState.lastMatch = FeedbackText.outcome("长按编号 ${plan.number}", ok)
            }
            is CommandRouting.Decision.LongPressText -> {
                val target = plan.target
                if (VoiceControlService.longPressText(target)) {
                    noteUserActionDispatched()
                    lastAction = VoiceControlService.lastLongPressPoint?.let { p ->
                        LastAction.LongPressPoint(p.first, p.second)
                    }
                    VoiceControlService.updateBar(FeedbackText.target(target, hold = true))
                    SessionState.lastMatch = "→ 长按「$target」"
                } else {
                    // 长按文字失败 → 回退精确命令（「按住不动」这类无参长按）
                    val strict = currentMatcher().matchStrictDetailed(text)
                    if (strict.ambiguous) {
                        Log.i(TAG, "同分歧义，忽略: [$text] 冲突词=${strict.tiedWords}")
                        DiagnosticsHelper.log("同分歧义已忽略: $text（${strict.tiedWords.joinToString("/")}）")
                        persistMiss(text)
                    } else if (strict.match != null) {
                        Log.i(TAG, "匹配: [$text] -> ${strict.match.matchedWord} (${strict.match.method})")
                        dispatchMatched(strict.match)
                    } else {
                        val fuzzy = matchFuzzySafely(text)
                        if (fuzzy != null) {
                            Log.i(TAG, "匹配: [$text] -> ${fuzzy.matchedWord} (${fuzzy.method})")
                            dispatchMatched(fuzzy)
                        } else {
                            // 长按文字没找到：同样静默忽略（商用原则）
                            Log.i(TAG, "长按未命中，忽略: [$text]")
                            DiagnosticsHelper.log("长按未命中: $text")
                        }
                    }
                }
            }
            is CommandRouting.Decision.DispatchCommand -> {
                Log.i(TAG, "匹配: [$text] -> ${plan.matchedWord} (${plan.method})")
                dispatchMatched(plan.match, focusedEdit = focusedEdit)
            }
            is CommandRouting.Decision.TapText -> {
                val (target, tapStatus, fallback) = SpokenTargetRouting.standard.resolve(
                    text, plan, currentMatcher(), VoiceControlService::tapTextDetailed,
                )
                currentSpeechAudit?.textTap(tapStatus)
                if (tapStatus == SilentCommandRecovery.TextTapStatus.DISPATCHED) {
                    noteUserActionDispatched()
                    VoiceControlService.updateBar(FeedbackText.target(target))
                    SessionState.lastMatch = "→ 点击「$target」"
                    // 文字点击成功也登记为可重复（v0.55）：媒体播放器里「暂停」就是文字点击
                    lastAction = VoiceControlService.lastTextTapPoint?.let { p ->
                        LastAction.TapPoint(p.first, p.second)
                    }
                } else if (fallback == null) {
                    Log.i(TAG, "文字目标未执行，不再改猜: [$text] -> [$target] $tapStatus")
                    DiagnosticsHelper.log("文字目标未执行: $text → $target ($tapStatus)")
                } else {
                    // 使用与应用名同场比较过的结果，不能再从旧规则重新猜一次。
                    val fuzzyResult = matchFuzzyOutcomeSafely(text, fallback)
                    // 2026-10-01：完整“数字+号”在文字目标不存在时恢复编号语义。
                    // 标准显示编号的模糊误路由可替换；绑定/其他动作/歧义不抢。
                    if (tryNumberSuffixRecovery(plan, text, utteranceId, tapStatus, fuzzyResult)) return
                    val fuzzy = fuzzyResult.match.takeUnless { fuzzyResult.ambiguous }
                    if (fuzzy != null) {
                        Log.i(TAG, "匹配: [$text] -> ${fuzzy.matchedWord} (${fuzzy.method})")
                        dispatchMatched(fuzzy, fallbackCheck)
                    } else {
                        if (tryM6Recovery(plan, text, utteranceId, tapStatus, fuzzyResult)) return
                        if (tryNumberRecovery(plan, text, utteranceId, tapStatus, fuzzyResult)) return
                        // 屏幕文字没找到：不操作也不提示，安静继续聆听（只记日志供诊断）。
                        // 商用原则：误识别不展示给用户
                        Log.i(TAG, "未命中，忽略: [$text]")
                        DiagnosticsHelper.log("文字未命中: $text")
                    }
                }
            }
            is CommandRouting.Decision.Ambiguous -> {
                currentSpeechAudit?.rejected("ambiguous")
                if (plan.original != null && plan.alternative != null) {
                    // 编号候选歧义（「点七六」范围内 76 与 6 都合法）：明确反馈并结束本句，
                    // 绝不落入文字点击/模糊匹配重新猜目标（原 resolveTapForExecution 语义）
                    DiagnosticsHelper.log("编号歧义[$utteranceId]: $text -> ${plan.original}/${plan.alternative}; 范围=${plan.range}")
                    VoiceControlService.warnBar(if (planCtx.gridShowing)
                        "请说「点击第${plan.alternative}格」"
                    else "请说完整编号")
                    SessionState.lastMatch = "→ 编号 ${plan.original}/${plan.alternative} 不明确（未执行）"
                    return
                }
                // 词表同分歧义：不按词表顺序替用户拍板，也不许文字点击/拼音模糊重猜。静默忽略留痕。
                Log.i(TAG, "同分歧义，忽略: [$text] 冲突词=${plan.tiedWords}")
                DiagnosticsHelper.log("同分歧义已忽略: $text（${plan.tiedWords.joinToString("/")}）")
                persistMiss(text)
            }
            is CommandRouting.Decision.NoMatch -> {
                // 模糊兜底（executor 回退路径）：仍无命中 → 静默继续聆听
                val fuzzyResult = matchFuzzyOutcomeSafely(text)
                val fuzzy = fuzzyResult.match.takeUnless { fuzzyResult.ambiguous }
                if (fuzzy != null) {
                    Log.i(TAG, "匹配: [$text] -> ${fuzzy.matchedWord} (${fuzzy.method})")
                    dispatchMatched(fuzzy, fallbackCheck)
                } else {
                    if (tryM6Recovery(plan, text, utteranceId,
                            SilentCommandRecovery.TextTapStatus.NOT_ATTEMPTED, fuzzyResult)) return
                    if (tryNumberRecovery(plan, text, utteranceId,
                            SilentCommandRecovery.TextTapStatus.NOT_ATTEMPTED, fuzzyResult)) return
                    // 未命中任何命令：静默继续聆听，不回显 ASR 原文（商用原则）。
                    // 原文进诊断缓冲（v0.55.3），并持久落盘（v0.56.26）积累真实听岔样本
                    Log.i(TAG, "未匹配，忽略: [$text]")
                    DiagnosticsHelper.log("命令未匹配: $text")
                    currentSpeechAudit?.ignored(if (fuzzyResult.ambiguous) "fuzzy_ambiguous" else "complete_chain_no_match")
                    persistMiss(text)
                }
            }
        }
    }

    private fun remainingUntil(deadlineMs: Long): Long =
        (deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    private fun scheduleRound(timing: SessionTiming) {
        handler.removeCallbacks(hardStopRunnable)
        handler.postDelayed(hardStopRunnable, remainingUntil(timing.hardDeadlineMs))
        scheduleSegment(timing)
        getSharedPreferences("app", MODE_PRIVATE).edit()
            .putLong(KEY_SESSION_ACTIVE_SINCE, System.currentTimeMillis()).apply()
    }

    private fun resetRound(text: String, capture: SpeechAudit.Capture, uid: String): Boolean {
        // 与录音线程的到期检查互斥。只更换计时，不重新申请麦克风。
        val next = synchronized(this) {
            if (!recording || stopRequested) return false
            val previous = sessionTiming ?: return false
            val fresh = previous.nextRound(text, capture.segmentAtMs, SystemClock.elapsedRealtime(),
                BuildConfig.DEBUG, capture.modeAtRecognition, speechAuditMode()) ?: return false
            sessionTiming = fresh
            fresh
        }
        scheduleRound(next)
        UsageLog.batchUpdates {
            UsageLog.appendHeard(capture.originalHearing ?: text, uid)
            SessionState.lastMatch = "→ 已重置（本轮 ${SessionTiming.MAX_MINUTES} 分钟）"
        }
        VoiceControlService.updateBar("已重置")
        updateNotification("正在聆听")
        return true
    }

    private fun scheduleSegment(timing: SessionTiming) {
        handler.removeCallbacks(watchdogRunnable)
        handler.removeCallbacks(warnRunnable)
        if (timing.confirmationsRemaining > 0)
            handler.postDelayed(watchdogRunnable, remainingUntil(timing.deadlineMs))
        handler.postDelayed(warnRunnable, remainingUntil(timing.reminderMs))
    }

    private fun stopExpiredSession(): Boolean {
        val timing = sessionTiming ?: return false
        val now = SystemClock.elapsedRealtime()
        if (!recording || !timing.expired(now)) return false
        val reason = if (now >= timing.hardDeadlineMs) "达到 ${SessionTiming.MAX_MINUTES} 分钟上限"
            else "确认超时（未收到「继续」）"
        releaseAndStop(reason)
        return true
    }

    private fun handleExtendSession() {
        val timing = sessionTiming
        val now = SystemClock.elapsedRealtime()
        when (timing?.continueAt(now) ?: SessionTiming.Continuation.EARLY) {
            SessionTiming.Continuation.EXPIRED -> stopExpiredSession()
            SessionTiming.Continuation.FINAL -> {
                val message = if (timing?.inReminderWindow(now) == true) timing.reminder(BuildConfig.DEBUG)
                    else "本轮聆听时长为 ${SessionTiming.MAX_MINUTES} 分钟"
                VoiceControlService.updateBar(message)
                SessionState.lastMatch = "→ $message"
            }
            SessionTiming.Continuation.EARLY -> {
                val suffix = timing?.let {
                    val seconds = (it.reminderMs - now + 999) / 1000
                    val wait = if (seconds >= 60) "${seconds / 60} 分 ${seconds % 60} 秒" else "$seconds 秒"
                    "（$wait 后提醒）"
                }.orEmpty()
                val message = "尚未到确认时间$suffix"
                VoiceControlService.updateBar("尚未到确认时间")
                SessionState.lastMatch = "→ $message"
            }
            SessionTiming.Continuation.ADVANCED -> {
                checkNotNull(timing)
                scheduleSegment(timing)
                val untilMinute = (timing.deadlineMs - timing.startedAtMs) / SessionTiming.MINUTE_MS
                val message = "已继续（至第 $untilMinute 分钟）"
                Log.i(TAG, "EXTEND 已确认 ${timing.confirmedCount}/${timing.totalConfirmations}")
                VoiceControlService.updateBar("已继续")
                SessionState.lastMatch = "→ $message"
                updateNotification("正在聆听")
            }
        }
    }

    // ---------- 参数化提取已全部收敛到 CommandRouting（2026-09-28 迁出，2026-09-29 全指令 ----------
    // 收敛轮起 handleRecognized 主链直接调用 planCommand——此前的同名薄委托已无调用者，
    // 予以删除；正则本体与历史教训注释（点辑四杂音容忍、十八截成8、农夫三字形、四是宽松
    // 数字等）都在 CommandRouting.kt。离线回归语料与产品路由走同一实现，不抄第二套。

    private fun executeTextEdit(edit: CommandRouting.Decision.TextEdit) {
        val success = when (edit) {
            is CommandRouting.Decision.DeleteCharacters -> if (VoiceControlService.deleteCharacters(edit.count))
                "删除 ${edit.count} 字" else null
            CommandRouting.Decision.InvalidDeletion -> {
                currentSpeechAudit?.rejected("invalid_delete_count")
                VoiceControlService.warnBar("每次可删 1 至 ${CommandRouting.MAX_DELETE_COUNT} 字")
                SessionState.lastMatch = "→ 删除字数超出范围"
                return
            }
            is CommandRouting.Decision.Replace -> VoiceControlService.replaceEditableText(edit.find, edit.replacement) {
                dictationTerms?.correct(it, CustomVocab.all(applicationContext)) ?: it
            }?.let { "已替换为「$it」" }
            is CommandRouting.Decision.MoveCursor -> if (VoiceControlService.moveEditableCursor(edit.characters)) {
                lastAction = LastAction.MoveCursor(edit.characters)
                VoiceControlService.consumeActionNote() ?: "光标已移动"
            } else null
            CommandRouting.Decision.IgnoreCursorMove -> return
        }
        currentSpeechAudit?.dispatched(SpeechAudit.Route.from(edit), success != null,
            if (success == null) "executor_rejected" else null)
        if (success != null) {
            noteUserActionDispatched()
            if (edit !is CommandRouting.Decision.MoveCursor) lastAction = null
            VoiceControlService.updateBar(when (edit) {
                is CommandRouting.Decision.MoveCursor -> "已移动"
                is CommandRouting.Decision.DeleteCharacters -> success
                else -> "已替换"
            })
            SessionState.lastMatch = "→ $success"
            vibrateFeedback()
        } else {
            val reason = VoiceControlService.consumeActionNote() ?: "未找到输入框"
            VoiceControlService.warnBar(reason)
            SessionState.lastMatch = "→ $reason"
        }
    }

    /** 进入长按待命模式：顶部横条提示，等待报数字或「中间」 */
    private fun enterLongPressMode() {
        longPressMode = true
        VoiceControlService.setBarStatus("长按模式")
        handler.removeCallbacks(longPressModeRunnable)
        handler.postDelayed(longPressModeRunnable, LONG_PRESS_MODE_TIMEOUT_MS)
    }

    /** 退出长按待命模式（收到数字/「中间」/「退出」或超时） */
    private fun exitLongPressMode() {
        if (!longPressMode) return
        longPressMode = false
        handler.removeCallbacks(longPressModeRunnable)
    }

    /** 长按待命模式下处理下一句：数字→长按编号；中间→长按屏幕；退出→取消 */
    /** 长按待命模式下处理下一句：意图分类已提取到 CommandRouting.planLongPressStandby
     *  （2026-09-29 收尾项3，纯函数可 JVM 离线回归）；此处只保留执行。 */
    private fun handleLongPressMode(text: String) {
        when (val plan = CommandRouting.planLongPressStandby(text, VoiceControlService.isGridShowing())) {
            is CommandRouting.StandbyDecision.CancelStandby -> {
                exitLongPressMode()
                VoiceControlService.updateBar("取消长按")
                SessionState.lastMatch = "→ 退出长按模式"
            }
            is CommandRouting.StandbyDecision.EditCommand -> {
                exitLongPressMode()
                VoiceControlService.updateBar(plan.word)
                SessionState.lastMatch = "→ ${plan.word}（已取消长按）"
                currentMatcher().matchStrict(plan.word)?.let { dispatchMatched(it) }
            }
            is CommandRouting.StandbyDecision.PressCenter -> {
                val ok = VoiceControlService.longPressCenter()
                if (ok) {
                    noteUserActionDispatched()
                    // 2026-09-30：成功登记长按点位（重复回放屏幕中心同一点）
                    VoiceControlService.lastLongPressPoint?.let { p ->
                        lastAction = LastAction.LongPressPoint(p.first, p.second)
                    }
                }
                if (ok) VoiceControlService.updateBar("长按中间")
                SessionState.lastMatch = FeedbackText.outcome("长按屏幕中间", ok)
                exitLongPressMode()
                if (!ok) restoreBarStatus.run()
            }
            is CommandRouting.StandbyDecision.StandbyNumber -> {
                // 网格显示时长按格子（v0.57.20：网格定位说「长按」进待命、报数字归格子），否则长按编号
                val ok = if (plan.gridCell) VoiceControlService.longPressGridCell(plan.number)
                else VoiceControlService.longPressLabel(plan.number)
                if (ok) {
                    noteUserActionDispatched()
                    // 2026-09-30：成功登记点位（格子=lastGridTapPoint / 编号=lastLongPressPoint），
                    // 重复回放同一点位——此前待命内长按成功不登记，重复会误放更早的动作
                    if (plan.gridCell) {
                        VoiceControlService.lastGridTapPoint?.let { p ->
                            lastAction = LastAction.LongPressPoint(p.first, p.second)
                        }
                    } else {
                        VoiceControlService.lastLongPressPoint?.let { p ->
                            lastAction = LastAction.LongPressPoint(p.first, p.second)
                        }
                    }
                }
                val what = if (plan.gridCell) "第 ${plan.number} 格" else "编号 ${plan.number}"
                if (ok) VoiceControlService.updateBar("长按 ${plan.number}")
                SessionState.lastMatch = FeedbackText.outcome("长按$what", ok)
                exitLongPressMode()
                if (!ok) restoreBarStatus.run()
            }
            is CommandRouting.StandbyDecision.KeepWaiting -> {
                // 其他：保持长按模式，重新计时
                handler.removeCallbacks(longPressModeRunnable)
                handler.postDelayed(longPressModeRunnable, LONG_PRESS_MODE_TIMEOUT_MS)
                VoiceControlService.setBarStatus("长按模式")
            }
        }
    }

    // 仅在本句主线程派发期间有效，绝不复用上一句的音频判决。
    private var currentAudioDecision: AudioDecisionOutcome? = null
    private var currentSpeechAudit: SpeechAudit.Recorder? = null
    private val speechAssetFingerprint: String? by lazy {
        runCatching { assets.open("audio_decision_assets.sha256").use { SpeechAudit.digest(it.readBytes()) } }.getOrNull()
    }
    private fun speechAuditMode(): String = when {
        captureArmed -> "capture"
        longPressMode -> "long_press_standby"
        dictationMode -> "dictation"
        else -> "ordinary"
    }
    private var currentNumberRequest: NumberReviewContext.Request? = null
    private val numberTapDispatcher = NumberTapDispatcher()
    private val numberSuffixRecovery = NumberSuffixRecovery(numberTapDispatcher)
    private val m6Recovery = SilentCommandRecovery()
    private val numberSilentRecovery = NumberSilentRecovery()
    private var currentDecisionDisposition: String? = null
    // M5：用户可读的处置短标签（已复核一致/已纠正/暂时不可用…），与专业详情（disposition）分层
    private var currentDecisionLabel: String? = null

    /** 模糊兜底统一入口（2026-09-29 收尾项2）：同分、不同动作=明确歧义 → 留痕并返回 null，
     *  不再按词表顺序替用户猜动作（旧实现取 JSON 先出现者）；同分自定义绑定优先由
     *  matchFuzzyDetailed 内部保证（v0.39.0 既有规则） */
    private fun matchFuzzySafely(text: String): CommandMatcher.Match? =
        matchFuzzyOutcomeSafely(text).let { if (it.ambiguous) null else it.match }

    private fun matchFuzzyOutcomeSafely(
        text: String,
        outcome: CommandMatcher.StrictOutcome = currentMatcher().matchFuzzyDetailed(text),
    ): CommandMatcher.StrictOutcome {
        if (outcome.ambiguous) {
            Log.i(TAG, "模糊同分歧义，忽略: [$text] 冲突词=${outcome.tiedWords}")
            DiagnosticsHelper.log("模糊同分歧义已忽略: $text（${outcome.tiedWords.joinToString("/")}）")
            persistMiss(text)
            return outcome
        }
        return outcome
    }

    /** 两条旧链静默出口在此会合；不抢已有动作，不替失败手势补发另一动作。 */
    private fun tryM6Recovery(plan: CommandRouting.Decision, text: String, uid: String,
                              tapStatus: SilentCommandRecovery.TextTapStatus,
                              fuzzy: CommandMatcher.StrictOutcome): Boolean {
        val result = m6Recovery.attempt(plan, text, tapStatus, fuzzy,
            SilentCommandRecovery.Context(
                enabled = m6ShadowEnabled && AudioDecision.isEnabled(this),
                active = recording && !stopRequested,
                normalMode = !dictationMode && !captureArmed && !longPressMode,
                uid = uid, latestUid = "$sessionTag-u$utteranceSeq",
                focusedEditable = CursorReviewPolicy.ENABLED && VoiceControlService.hasFocusedEditableForCursor(),
                cursorEnabled = CursorReviewPolicy.ENABLED),
            currentAudioDecision?.m6Top,currentAudioDecision?.cursorTop) { action ->
                dispatchCommand(action,focusedEditOnly = action in CursorReviewPolicy.ACTIONS)
            } ?: return false
        val note = VoiceControlService.consumeActionNote()
        val actionName = FeedbackText.command(result.action)
        currentDecisionLabel = if (result.dispatched) "声音复核救回" else "声音复核未执行"
        currentDecisionDisposition = "M6救回：旧链无候选 → ${result.action}；派发=${result.dispatched}"
        SessionState.lastMatch = note ?: if (result.dispatched)
            "→ $actionName（声音复核后已派发）" else "→ ${actionName}未派发（声音复核）"
        if (!result.dispatched || note != null) VoiceControlService.warnBar(note ?: "${actionName}未执行")
        else VoiceControlService.updateBar(actionName)
        DiagnosticsHelper.log("M6救回[$uid]: [$text] ${result.action} dispatched=${result.dispatched}")
        if (result.dispatched) vibrateFeedback()
        return true
    }

    /** 完整“数字+号”语义恢复：文字不存在才参与，不新增编码或IPC请求。 */
    private fun tryNumberSuffixRecovery(plan: CommandRouting.Decision, text: String, uid: String,
                                        tapStatus: SilentCommandRecovery.TextTapStatus,
                                        fuzzy: CommandMatcher.StrictOutcome): Boolean {
        val live = NumberReviewContext.Live("$sessionTag-u$utteranceSeq", sessionGeneration,
            // “数字+号”是既有文字语义恢复，与已移除的声音二审解耦。
            true, recording && !stopRequested,
            !dictationMode && !captureArmed && !longPressMode, VoiceControlService.numberReviewSnapshot())
        val restored = numberSuffixRecovery.attempt(plan, text, tapStatus, fuzzy, currentMatcher(),
            VoiceControlService.isLabelsVisible(), VoiceControlService.isGridShowing(), currentNumberRequest, live,
            currentAudioDecision?.numTop, currentAudioDecision?.numPairTop,
            confirmation = currentAudioDecision?.numSegmentTop, tap = VoiceControlService::tapLabel) ?: return false
        val result = restored.dispatch
        if (!result.attempted) {
            currentSpeechAudit?.rejected(result.rejection ?: "suffix_already_handled")
            return true // 同句已消费，不重复反馈，也不落回模糊派发。
        }
        currentSpeechAudit?.dispatched(SpeechAudit.Route("tap_number", result.number), result.dispatched, result.rejection)
        val number = result.number
        val correction = result.correction
        val note = "（编号语义恢复）" + if (correction != null)
            "（声音复核：${correction.fromNumber}→${correction.toNumber}）" else ""
        if (result.dispatched) {
            noteUserActionDispatched()
            lastAction = LastAction.TapLabel(number)
            vibrateFeedback()
        }
        currentDecisionLabel = if (correction != null) "已纠正" else "未参与"
        currentDecisionDisposition = "编号语义恢复：${restored.textNumber}→$number；" +
            "替换显示编号模糊命中=${restored.replacedShowLabels}；声音改号=${correction != null}；派发=${result.dispatched}"
        SessionState.lastMatch = if (result.dispatched) "→ 点击编号 $number（已派发）$note"
            else "→ 编号 $number 未派发$note"
        if (result.dispatched) VoiceControlService.updateBar("点击 $number")
        else VoiceControlService.warnBar("编号 $number 未执行")
        DiagnosticsHelper.log("编号语义恢复[$uid]: [$text] ${restored.textNumber}→$number " +
            "replacedShowLabels=${restored.replacedShowLabels} soundCorrection=${correction != null} dispatched=${result.dispatched}")
        return true
    }

    /** 数字静默出口：原数字/文字/模糊/已有声音链全部没动作后才参与。 */
    private fun tryNumberRecovery(plan: CommandRouting.Decision, text: String, uid: String,
                                  tapStatus: SilentCommandRecovery.TextTapStatus,
                                  fuzzy: CommandMatcher.StrictOutcome): Boolean {
        val live = NumberReviewContext.Live("$sessionTag-u$utteranceSeq",sessionGeneration,
            m6ShadowEnabled && AudioDecision.isEnabled(this),recording && !stopRequested,
            !dictationMode && !captureArmed && !longPressMode,VoiceControlService.numberReviewSnapshot())
        val result = numberSilentRecovery.attempt(plan,text,tapStatus,fuzzy,currentNumberRequest,live,
            currentAudioDecision?.numSegmentTop,VoiceControlService::tapLabel) ?: return false
        currentSpeechAudit?.dispatched(SpeechAudit.Route("tap_number", result.number), result.dispatched)
        if (result.dispatched) {
            noteUserActionDispatched()
            lastAction = LastAction.TapLabel(result.number)
        }
        currentDecisionLabel = if (result.dispatched) "声音复核救回" else "声音复核未执行"
        currentDecisionDisposition = "数字救回：完整旧链静默 → ${result.number}；派发=${result.dispatched}"
        SessionState.lastMatch = if (result.dispatched) "→ 点击编号 ${result.number}（声音复核后已派发）"
            else "→ 编号 ${result.number} 未派发（声音复核）"
        if (result.dispatched) VoiceControlService.updateBar("点击 ${result.number}")
        else VoiceControlService.warnBar("编号 ${result.number} 未执行")
        DiagnosticsHelper.log("数字救回[$uid]: [$text] target=${result.number} dispatched=${result.dispatched}")
        if (result.dispatched) vibrateFeedback()
        return true
    }

    /** 执行匹配到的命令；含「退出」安全红线。 */
    private fun dispatchMatched(matched: CommandMatcher.Match, fallbackCheck: SpeechReview.FallbackCheck? = null,
                                focusedEdit: Boolean = false) {
        if (fallbackCheck != null && fallbackCheck.contradicts(matched, currentMatcher())) {
            currentSpeechAudit?.rejected("conflicting_fuzzy_action")
            SessionState.lastMatch = "→ 两次识别结果不一致（未执行）"
            return
        }
        currentSpeechAudit?.matched(matched, currentMatcher().isCustomMatch(matched))
        // 2026-09-14 用户日志实锤：闲话「走出」被 pinyin_fuzzy 掰成「退出」→ 会话无辜断开
        // （"用一半自动退出聆听"）。会话终结类命令（退出/锁屏）不接受模糊命中——
        // 同音字仍可退（pinyin_exact），只有"差一个音"这种最易误触的档位对危险命令闭嘴
        if (matched.method == "pinyin_fuzzy" &&
            (matched.action == "exit_session" || matched.action == "lock_screen")
        ) {
            // 2026-09-15 用户日志实锤反面：真「退出」被 ASR 连听成「走出」四次、守卫全拦
            // = 用户被反锁（麦克风占着退不掉，最恶性场景）。升级阶梯：30 秒内近似退出
            // 被拦 3 次判定为真实退出请求、第 3 次放行——闲话不会连说三遍，被困者一定会
            val attempts = fuzzyExitRejects.record(matched.action, SessionState.lastText, SystemClock.elapsedRealtime())
            if (attempts == 3) {
                Log.w(TAG, "FUZZY_GUARD 升级：30 秒内第 3 次近似退出，按真实退出放行")
                DiagnosticsHelper.log("近似退出连说 3 次，守卫升级放行")
                VoiceControlService.updateBar("已退出")
                SessionState.lastMatch = "→ 退出（连续三次近似口令）"
                releaseAndStop("近似退出第 3 次（守卫升级）")
                return
            }
            Log.i(TAG, "FUZZY_GUARD 拒绝模糊命中危险命令：[${SessionState.lastText}] -> ${matched.matchedWord}")
            currentSpeechAudit?.rejected("dangerous_fuzzy_match")
            DiagnosticsHelper.log("模糊命中危险命令已忽略：${SessionState.lastText} ≈ ${matched.matchedWord}")
            if (attempts == 2) {
                // 第二次给出明确指引：被识别困住的用户需要知道出口
                VoiceControlService.updateBar("请说「退出」")
            }
            return
        }
        if (matched.action == "exit_session") {
            releaseAndStop("识别到「退出」")
            return
        }
        if (matched.method == "pinyin_fuzzy" && currentMatcher().lacksVolumeEvidence(SessionState.lastText, matched)) {
            currentSpeechAudit?.rejected("uncertain_volume")
            return
        }
        if (currentMatcher().unsafeEditGuess(SessionState.lastText, matched)) {
            currentSpeechAudit?.rejected("uncertain_edit")
            val hint = if (matched.action == "text_clear") "未能确认清空口令" else "未能确认编辑口令"
            SessionState.lastMatch = "→ $hint"
            VoiceControlService.updateBar(hint)
            return
        }
        // 轻声回放发现「我不想锁屏」会被当作「锁屏」。保留紧急退出、整句口令和自定义绑定。
        if (!dictationMode && !captureArmed && !longPressMode &&
            currentMatcher().negatesAction(SessionState.lastText, matched)) {
            currentSpeechAudit?.rejected("negated_command")
            SessionState.lastMatch = "→ 口令含否定词或开头不明确（未执行）"
            return
        }
        // 「长按/按住」（无参数）→ 进入长按待命模式（两步式，提升「动词+数字」识别率）
        if (matched.action == "long_press") {
            enterLongPressMode()
            SessionState.lastMatch = "→ 长按模式"
            return
        }
        // 数字绑定动作（v0.50.0）：执行路径与原生「点击编号 N / 点击第 N 格」完全一致，
        // 含「重复一次」的 lastAction 记录；横条/使用记录口径也对齐原生
        if (matched.action.startsWith("tap_number_")) {
            val n = matched.action.removePrefix("tap_number_").toIntOrNull() ?: return
            val ok = VoiceControlService.tapLabel(n)
            currentSpeechAudit?.dispatched(SpeechAudit.Route("tap_number", n), ok)
            if (ok) {
                noteUserActionDispatched()
                lastAction = LastAction.TapLabel(n)
            }
            if (ok) VoiceControlService.updateBar("点击 $n")
            SessionState.lastMatch = FeedbackText.outcome("点击编号 $n", ok)
            if (ok) vibrateFeedback()
            return
        }
        if (matched.action.startsWith("grid_tap_")) {
            val n = matched.action.removePrefix("grid_tap_").toIntOrNull() ?: return
            // 网格没显示时不能点：currentTapPoint 无网格会兜底屏幕中心（原生路径有 gridShowing 前置，此处对齐）
            if (!VoiceControlService.isGridShowing()) {
                VoiceControlService.warnBar("请先显示网格")
                SessionState.lastMatch = "→ 点击第 $n 格（网格未显示）"
                return
            }
            val ok = VoiceControlService.tapGridCell(n)
            if (ok) {
                noteUserActionDispatched()
                VoiceControlService.lastGridTapPoint?.let { p ->
                    lastAction = LastAction.TapPoint(p.first, p.second)
                }
            }
            if (ok) VoiceControlService.updateBar("点击 $n")
            SessionState.lastMatch = FeedbackText.outcome("点击第 $n 格", ok)
            if (ok) vibrateFeedback()
            return
        }
        // 2026-10-02：真实“增加音量”被dec@0.937反向派发，完整文字及用户绑定不再被二类高分覆盖。
        // 残缺/同音候选仍可按声音改判；共用派发口保证本句只执行一个方向，不自动补发。
        if (matched.action == "volume_up" || matched.action == "volume_down") {
            val enhancedEnabled = AudioDecision.isEnabled(this)
            val dispatch = AudioDecisionRouting.dispatchVolume(SessionState.lastText, matched,
                enhancedEnabled, currentAudioDecision, currentMatcher().isCustomMatch(matched)
            ) { action -> dispatchCommand(action) }
            val resolution = dispatch.resolution
            currentDecisionDisposition = resolution.description
            currentDecisionLabel = resolution.label
            if (resolution.overrideBlocked || resolution.action != matched.action) {
                Log.i(TAG, "AUDIO_DECISION 音量处置：${resolution.description}（原文=${SessionState.lastText}）")
                DiagnosticsHelper.log("音量处置: ${SessionState.lastText} ${resolution.description}")
            }
            val note = VoiceControlService.consumeActionNote()
            val resultText = AudioDecisionRouting.volumeResultText(dispatch, note)
            val bar = AudioDecisionRouting.volumeBarText(dispatch, note)
            if (dispatch.dispatched && note.isNullOrBlank()) VoiceControlService.updateBar(bar)
            else VoiceControlService.warnBar(bar)
            SessionState.lastMatch = resultText
            if (dispatch.dispatched) vibrateFeedback()
            return
        }
        // 音量/摇移命令：执行器可能带回附加提示（如「已达安全上限」「桌面不支持摇移」），
        // 优先展示提示，不被通用文案顶掉
        val actionName = FeedbackText.command(matched.action)
        if (matched.action in NOTE_ACTIONS) {
            val ok = dispatchCommand(matched.action, focusedEditOnly = focusedEdit)
            val note = VoiceControlService.consumeActionNote()
            if (note != null) VoiceControlService.warnBar(note)
            else if (ok) VoiceControlService.updateBar(actionName)
            SessionState.lastMatch = note ?: FeedbackText.outcome(actionName, ok)
            return
        }
        // 标准导航的否定/问句守卫放在统一派发口，严格与模糊入口均不能绕过。
        // 拒绝后本句已处理，不再补猜、不派发、不取消正在执行的旧任务。
        val navigationOutcome = NavigationIntentGuard.dispatch(
            // 保留既有文字否定/询问保护，不依赖声音二审开关。
            SessionState.lastText, matched, true,
            !dictationMode && !captureArmed && !longPressMode, currentMatcher().isCustomMatch(matched)
        ) { dispatchCommand(matched.action) }
        if (navigationOutcome.rejection != null) {
            val reason = navigationOutcome.rejection.description
            currentSpeechAudit?.rejected("navigation_${navigationOutcome.rejection.name.lowercase(java.util.Locale.US)}")
            DiagnosticsHelper.log("导航意图保护：[${currentNumberRequest?.uid.orEmpty()}] [${SessionState.lastText}] -> ${matched.action}，$reason")
            VoiceControlService.updateBar(reason)
            SessionState.lastMatch = "→ 未执行导航（$reason）"
            return
        }
        val ok = navigationOutcome.dispatched
        if (ok) VoiceControlService.updateBar(actionName)
        SessionState.lastMatch = FeedbackText.outcome(actionName, ok)
        if (ok) vibrateFeedback()
    }

    /** 震动反馈（设置页开关，默认关）：命令执行成功短震 30ms——触觉确认对无障碍用户有价值 */
    private fun vibrateFeedback() {
        if (!getSharedPreferences("app", MODE_PRIVATE).getBoolean("vibrate_feedback", false)) return
        val vib = getSystemService(VIBRATOR_SERVICE) as? android.os.Vibrator ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(android.os.VibrationEffect.createOneShot(30, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(30)
            }
        }
    }

    /** 数字同音纠正与解析：v0.55.11 表大扩容并抽到 DigitParser（纯 Kotlin，JVM 单测固化），此处仅委托 */
    private fun normalizeDigitHomophones(s: String): String = DigitParser.normalizeDigitHomophones(s)
    private fun parseChineseNumber(s: String): Int? = DigitParser.parseChineseNumber(s)

    // 重复/替换匹配已迁至 CommandRouting（REPEAT_REGEX 的农夫三字形、loose 兜底窄口径
    // 等历史注释随实现迁移）；本类经上方薄委托调用

    /** 处理「重复 N 次」：校验上限、回放上一次动作。uid=发起句身份（2026-09-30）：
     *  异步结果（完成/停止/替换/中止）按它写回**原句**的使用记录条目，不串到后来的句子。 */
    private fun handleRepeat(times: Int, utteranceId: String = "") {
        when {
            // 2026-09-30 边界修复：「重复0次」当场拒绝——0 次若启动任务会立即耗尽 remaining
            // 且无任何结果事件，记录永久停在「已开始」
            times <= 0 -> {
                VoiceControlService.warnBar("重复次数不能少于 1 次")
                SessionState.lastMatch = CommandRouting.RepeatOutcomeText.rejectedZero()
            }
            times > MAX_REPEAT -> {
                VoiceControlService.warnBar("最多可重复 $MAX_REPEAT 次")
                SessionState.lastMatch = "→ 重复次数超过上限（最多 $MAX_REPEAT 次）"
            }
            lastAction == null -> {
                VoiceControlService.updateBar(FeedbackText.NO_REPEAT)
                SessionState.lastMatch = "→ ${FeedbackText.NO_REPEAT}"
            }
            repeatTask != null -> {
                // 一次只保留一个重复任务；新请求替换尚未执行的次数，不叠加、不并行。
                // 被替换的旧请求按其发起句 uid 如实写回（已派发 X/N），新请求独立记账
                val old = repeatTask
                if (old != null) {
                    repeatRunnable?.let(handler::removeCallbacks)
                    repeatTask = null
                    repeatRunnable = null
                    old.cancel(CommandRouting.RepeatTask.CancelReason.REPLACED_BY_REPEAT)
                }
                repeatLastAction(times, utteranceId)
                VoiceControlService.updateBar("已改为重复 $times 次")
                SessionState.lastMatch = "→ 重复 $times 次（已替换上次请求）"
            }
            else -> {
                repeatLastAction(times, utteranceId)
                VoiceControlService.updateBar("重复 $times 次")
                // 2026-09-29 执行反馈分层：回放是异步链，派发瞬间没有「已全部执行」的证据——
                // 不提前报告成功；完成时按 uid 写回「已全部派发」（2026-09-30 口径），失败写回「已停止」
                SessionState.lastMatch = CommandRouting.RepeatOutcomeText.started(times)
            }
        }
    }

    /** 一次「重复 N 次」的异步回放任务（状态机在 CommandRouting.RepeatTask，生产/测试同一实现）：
     *  repeatRunnable=驱动它的队列句柄（取消时 removeCallbacks 用）。 */
    private var repeatTask: CommandRouting.RepeatTask? = null
    private var repeatRunnable: Runnable? = null

    /** 用户派发了新的可执行动作（2026-09-30 收尾轮用户拍板策略）：取消旧重复任务的剩余
     *  次数并按旧任务 uid 记「被新命令中止（已派发 X/N）」——重点防旧点击在新页面继续执行；
     *  不自动补点/重试。「退出」仍立即结束（releaseAndStop 记「会话结束」）；新重复请求
     *  替换旧请求走 REPLACED_BY_REPEAT 口径。 */
    private fun noteUserActionDispatched() {
        recentMotion = null
        val task = repeatTask ?: return
        repeatRunnable?.let(handler::removeCallbacks)
        repeatTask = null
        repeatRunnable = null
        task.cancel(CommandRouting.RepeatTask.CancelReason.NEW_COMMAND)
    }

    /** 串行回放上一次动作 times 次。滑块和音量逐次核对限速，其他动作沿用原间隔。
     *  状态机=CommandRouting.RepeatTask（迟到横条抑制/计数/文案/终态在生产与测试同一实现）；
     *  间隔按动作类型取安全串行值（长按 750ms，2026-09-30 冲突修复）。 */
    private fun repeatLastAction(times: Int, utteranceId: String) {
        val la = lastAction ?: return
        val volume = (la as? LastAction.Command)?.action?.takeIf { it == "volume_up" || it == "volume_down" }
        val host = object : CommandRouting.RepeatTask.Host {
            private var adjustmentFailure: String? = null
            override fun dispatchRepeatAction(): Boolean = when (la) {
                is LastAction.Slider -> {
                    val snapshot = la.replay.current(VoiceControlService.numberReviewSnapshot(),
                        VoiceControlService.motionPage())
                    val result = if (snapshot == null || VoiceControlService.isGridShowing())
                        SliderControl.Result.CHANGED else sendAdjustment(la.replay.plan, snapshot)
                    if (!result.sent) adjustmentFailure = result.feedback(la.replay.plan.increase)
                    result.sent
                }
                is LastAction.MoveCursor -> VoiceControlService.moveEditableCursor(la.characters)
                    .also { VoiceControlService.consumeActionNote() }
                is LastAction.Command -> when {
                    la.focusedEditOnly -> VoiceControlService.executeFocusedEdit(la.action)
                    volume == null -> VoiceControlService.execute(la.action)
                    !allowCircuitAction(la.action) -> false
                    else -> {
                        lastExecTime[la.action] = SystemClock.elapsedRealtime()
                        val sent = VoiceControlService.execute(la.action)
                        // 音量到底或达到保护线时执行器仍会弹出面板，不能把它算成又调了一格。
                        adjustmentFailure = VoiceControlService.consumeActionNote()
                        sent && adjustmentFailure == null
                    }
                }
                is LastAction.TapLabel -> VoiceControlService.tapLabel(la.number)
                is LastAction.TapPoint -> {
                    Log.i(TAG, "重复：原坐标再点 (${la.x.toInt()},${la.y.toInt()})")
                    VoiceControlService.tapAtPoint(la.x, la.y)
                }
                is LastAction.LongPressPoint -> {
                    Log.i(TAG, "重复：原坐标再长按 (${la.x.toInt()},${la.y.toInt()})")
                    VoiceControlService.longPressAtPoint(la.x, la.y)
                }
            }.also { ok ->
                if (ok && la is LastAction.Command) rememberMotion(la.action) else recentMotion = null
            }
            override fun recordOutcome(uid: String, text: String) { UsageLog.updateOutcome(uid, text) }
            override fun showBar(text: String) { VoiceControlService.warnBar(adjustmentFailure ?: text) }
            override fun currentUtteranceSeq(): Int = utteranceSeq
            override fun sessionActive(): Boolean = recording
        }
        // 2026-09-30 收尾漏洞②：startSeq 用**发起句**的序号（从 utteranceId 解析，格式
        // "g{gen}-{rand}-u{seq}"）——不重新读全局 utteranceSeq（识别线程可能已因下一句
        // 识别而递增；若误用已增长值，本句的迟到失败会顶掉下一句的胶囊）
        val startSeq = utteranceId.substringAfterLast("-u").toIntOrNull() ?: utteranceSeq
        val task = CommandRouting.RepeatTask(utteranceId, times, startSeq, host)
        val runnable = object : Runnable {
            override fun run() {
                if (repeatTask !== task) return   // 已被新命令/新重复/会话结束取消：迟到回调拒绝执行
                if ((la is LastAction.Slider || volume != null) && recording) {
                    // 默认重复间隔 620 ms 短于调节冷却 800 ms。只在派发前等待，不重试已发的操作。
                    val next = if (volume == null) nextSliderAt else (lastExecTime[volume] ?: 0L) + COOLDOWN_MS
                    val delay = SliderControl.repeatDelay(SystemClock.elapsedRealtime(), next, shortcutDelay())
                    if (delay > 0L) {
                        handler.postDelayed(this, delay)
                        return
                    }
                }
                val again = task.step()
                if (!again) {
                    // 2026-09-30 收尾漏洞①：任务终结（完成/失败/会话中止）→ 清除句柄。
                    // 状态机已进终态（后续 cancel 静默返回），此处再清句柄双保险——
                    // 之后的新命令/新重复/退出不会看到旧任务，已定结果不被改写
                    if (repeatTask === task) {
                        repeatTask = null
                        repeatRunnable = null
                    }
                    return
                }
                // 长按手势时长 650ms > 默认间隔 620ms：长按类取安全串行间隔，防止
                // 下一次派发打断未完成的长按（派发成功≠手势完成，750ms 只降风险不是完成证明）
                val interval = CommandRouting.repeatIntervalMs(
                    la is LastAction.LongPressPoint, REPEAT_INTERVAL_MS,
                    VoiceControlService.LONG_PRESS_DURATION_MS)
                handler.postDelayed(this, interval)
            }
        }
        repeatTask = task
        repeatRunnable = runnable
        handler.post(runnable)
    }

    private fun handleShortcut(text: String, ordinary: Boolean): Boolean {
        if (!ordinary) return false
        val shortcuts = VoiceControlService.shortcuts ?: return false
        if (shortcuts.playing) {
            shortcuts.stop()
            if (text == "停止快捷操作") {
                VoiceControlService.updateBar("快捷操作停止")
                SessionState.lastMatch = "快捷操作停止"
                return true
            }
        }
        val message = when {
            shortcuts.recording && text in setOf("拖动起点", "拖动终点") ->
                shortcuts.markDrag(text == "拖动终点")
            !shortcuts.demonstrating -> {
                val shortcut = ShortcutWords.resolve(text, ordinary) { ShortcutStore(this).get(it) } ?: return false
                val generation = sessionGeneration
                noteUserActionDispatched()
                lastAction = null
                shortcuts.play(shortcut, { recording && isSessionCurrent(generation) && !stopExpiredSession() },
                    { allowCircuitAction("shortcut") }, { shortcutDelay() })
            }
            else -> return false
        }
        SessionState.lastMatch = message
        VoiceControlService.updateBar(message)
        return true
    }

    private fun shortcutDelay(): Long {
        val now = SystemClock.elapsedRealtime()
        trimActionHistory(now)
        return if (execHistory.size < CIRCUIT_MAX_EXEC - 1) 0L
            else (execHistory.first() + CIRCUIT_WINDOW_MS + 1 - now).coerceAtLeast(1L)
    }

    private fun trimActionHistory(now: Long) {
        while (execHistory.isNotEmpty() && now - execHistory.first() > CIRCUIT_WINDOW_MS) execHistory.removeFirst()
    }

    private fun allowCircuitAction(action: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        trimActionHistory(now)
        execHistory.addLast(now)
        if (execHistory.size < CIRCUIT_MAX_EXEC) return true
        currentSpeechAudit?.dispatched(SpeechAudit.Route(action), false, "circuit_breaker")
        DiagnosticsHelper.log("熔断触发：${CIRCUIT_WINDOW_MS / 1000}s 内 ${execHistory.size} 次")
        releaseAndStop("连续操作触发保护")
        return false
    }

    private var nextSliderAt = 0L
    private fun sendAdjustment(plan: CommandRouting.Decision.AdjustSlider, snap: NumberReviewContext.Snapshot?) =
        VoiceControlService.adjustSlider(plan, snap) { volume ->
            val action = if (!volume) SpeechAudit.Route.from(plan).key() else if (plan.increase) "volume_up" else "volume_down"
            val now = SystemClock.elapsedRealtime()
            if (now - (lastExecTime[action] ?: 0L) < COOLDOWN_MS || !allowCircuitAction(action)) false
            else {
                lastExecTime[action] = now
                nextSliderAt = now + COOLDOWN_MS
                true
            }
        }

    /** 2026-12-21：滑块也支持明确的「重复」，只记录实际派发成功的那一根。 */
    private fun adjustSlider(plan: CommandRouting.Decision.AdjustSlider): Boolean {
        val route = SpeechAudit.Route.from(plan)
        val request = currentNumberRequest
        val snap = if (request == null) VoiceControlService.numberReviewSnapshot() else request.snapshot
        val page = VoiceControlService.motionPage()
        val result = sendAdjustment(plan, snap)
        if (!recording) return false
        currentSpeechAudit?.dispatched(route, result.sent, if (result.sent) null else result.name.lowercase())
        noteUserActionDispatched()
        lastAction = if (result.sent) SliderControl.Replay.remember(plan, snap, page)?.let { LastAction.Slider(it) }
            else null
        if (result.sent) {
            vibrateFeedback()
        }
        val message = if (result.sent) "${plan.number} 号滑块${if (plan.increase) "调高" else "调低"}一格"
            else result.feedback(plan.increase)
        if (result.sent) VoiceControlService.updateBar(if (plan.increase) "增加 ${plan.number}" else "降低 ${plan.number}")
        else VoiceControlService.warnBar(message)
        SessionState.lastMatch = "→ $message"
        return result.sent
    }

    private fun armDictation(): Boolean {
        keyboardTarget = null
        if (!VoiceControlService.hasVisibleEditable()) {
            keyboardTarget = VoiceControlService.currentKeyboardEditor() ?: return false
        }
        dictationMode = true
        handler.removeCallbacks(dictationTimeoutRunnable)
        handler.postDelayed(dictationTimeoutRunnable, 12_000L)
        VoiceControlService.setBarStatus("听写中")
        SessionState.lastMatch = "→ 听写中"
        return true
    }

    /** 助手不能注入假语音。基础动作共用原派发器、限速和重复记录，动态目标由 LabRuntime 核对。 */
    private fun performAssistantAction(call: LabTools.Call): Boolean {
        if (lab?.entered != true || !ordinaryMicrophone() || stopExpiredSession() || !LabTools.valid(call)) return false
        val (id,arg) = call
        when (id) {
            "exit_session" -> { releaseAndStop("小助手结束聆听"); return true }
            "dictate" -> {
                if (!armDictation()) {
                    VoiceControlService.assistantMessage(FeedbackText.SELECT_EDITOR)
                    return false
                }
                return true
            }
            "repeat" -> { handleRepeat(arg.toInt()); return lastAction != null }
            "shortcut" -> {
                val ok = handleShortcut("执行"+arg,true)
                if (!ok) VoiceControlService.assistantMessage("未找到快捷操作")
                return ok
            }
            in LabTools.commands -> {
                // 这次操作命中保护上限时，也保留具体提示，避免被助手的通用回复覆盖。
                VoiceControlService.consumeActionNote()
                val sent = dispatchCommand(id)
                VoiceControlService.consumeActionNote()?.let { VoiceControlService.warnBar(it) }
                return sent
            }
            "slider_up","slider_down" ->
                return adjustSlider(CommandRouting.Decision.AdjustSlider(arg.toInt(),id == "slider_up"))
        }
        if (!allowCircuitAction("lab_"+id)) return false
        val controller = VoiceControlService.labService() ?: return false
        val sent = when (id) {
            "tap_text" -> VoiceControlService.tapText(arg)
            "hold_text" -> VoiceControlService.longPressText(arg)
            "tap_number" -> VoiceControlService.tapLabel(arg.toInt())
            "hold_number" -> VoiceControlService.longPressLabel(arg.toInt())
            "grid_zoom" -> VoiceControlService.zoomGrid(arg.toInt())
            "grid_tap" -> VoiceControlService.tapGridCell(arg.toInt())
            "grid_hold" -> VoiceControlService.longPressGridCell(arg.toInt())
            "grid_layout" -> LabTools.gridLayout(arg)?.let { VoiceControlService.layoutGrid(it) } != null
            "insert" -> controller.labEditor()?.let { controller.labInsert(it,arg) } == true
            "replace" -> VoiceControlService.replaceEditableText(arg.substringBefore('|'),arg.substringAfter('|')) != null
            "cursor" -> VoiceControlService.moveEditableCursor(arg.toInt())
            else -> false
        }
        VoiceControlService.consumeActionNote()
        if (sent) {
            noteUserActionDispatched()
            lastAction = when (id) {
                "tap_number" -> LastAction.TapLabel(arg.toInt())
                "cursor" -> LastAction.MoveCursor(arg.toInt())
                "grid_tap" -> VoiceControlService.lastGridTapPoint?.let { LastAction.TapPoint(it.first,it.second) }
                "grid_hold" -> VoiceControlService.lastGridTapPoint?.let { LastAction.LongPressPoint(it.first,it.second) }
                else -> null
            }
        }
        return sent
    }

    /** 把动作派发到无障碍服务执行，带冷却与熔断保护。 */
    private fun dispatchCommand(action: String, focusedEditOnly: Boolean = false): Boolean {
        // 无障碍服务未开启 → 无法执行；横条同步告知原因（商用级：失效必须可感知，不能静默）
        if (!VoiceControlService.isReady()) {
            currentSpeechAudit?.dispatched(SpeechAudit.Route(action), false, "accessibility_unavailable")
            Log.w(TAG, "无障碍服务未开启，无法执行：$action")
            SessionState.status = "无障碍服务已关闭\n请在应用中重新开启"
            VoiceControlService.warnBar("无障碍已关闭", persistent = true, critical = true)
            return false
        }

        val now = SystemClock.elapsedRealtime()

        // 冷却：同一命令冷却期内不重复执行（先判断；被冷却跳过的动作不计入熔断，避免正常快速操作被误判成循环）
        val last = lastExecTime[action] ?: 0L
        if (now - last < COOLDOWN_MS) {
            currentSpeechAudit?.dispatched(SpeechAudit.Route(action), false, "cooldown")
            Log.i(TAG, "命令冷却中，跳过：$action")
            return false
        }

        // 熔断：时间窗内「真正执行」次数过多 → 判定误循环，释放麦克风
        if (!allowCircuitAction(action)) return false
        lastExecTime[action] = now

        val ok = if (focusedEditOnly) VoiceControlService.executeFocusedEdit(action)
            else VoiceControlService.execute(action, currentNumberRequest?.uid.orEmpty())
        currentSpeechAudit?.dispatched(SpeechAudit.Route(action), ok, if (ok) null else "executor_rejected")
        Log.i(TAG, "执行动作：$action -> $ok")
        if (ok && action != "exit_session") {
            // v0.39.1：全部派发动作可被「重复」回放（白名单已废止，防"新功能忘登记"复发）。
            // exit_session 防御性排除：退出走红线直达，本处本就到不了，双保险
            // v0.57.21 轻点点中网格格心时记成点位动作（日志实锤：不记点位则「重复」重放
            // 轻点命令、网格已清 → 落到屏幕几何中心；记点位后重复=原位再点）
            if (action == "tap" && VoiceControlService.tapHitGridCenter) {
                VoiceControlService.lastGridTapPoint?.let { p ->
                    lastAction = LastAction.TapPoint(p.first, p.second)
                    Log.i(TAG, "轻点命中网格格心，可重复动作记为点位 (${p.first.toInt()},${p.second.toInt()})")
                } ?: run { lastAction = LastAction.Command(action) }
            } else {
                lastAction = LastAction.Command(action,focusedEditOnly)
                Log.i(TAG, "可重复动作已记录：$action")
            }
            // 2026-09-30 收尾轮用户拍板：用户派发了新的可执行命令 → 取消旧重复任务剩余次数
            //（防旧点击在新页面继续执行；重复回放不经 dispatchCommand，不会自杀）
            noteUserActionDispatched()
            rememberMotion(action)
            lab?.observed(action)
        }
        return ok
    }

    /** 会话期间屏幕常亮锁（v0.57.6 用户拍板方案 B）：
     *  语音操作不重置系统无操作息屏计时（注入手势也不算真人操作），看抖音非播放页 1 分钟灭屏，
     *  语音用户被迫反复唤醒。会话真正开始（识别线程提交）时获取，releaseAndStop 统一释放——
     *  说退出/看门狗到期/锁屏自动释放/熔断全走那条路，锁随会话同生共死，后台绝无残留；
     *  亮屏时长被会话硬顶（25 分钟）天然封顶，不违反「不长时间强制亮屏」红线（防电量耗尽无法求救）。
     *  双通道（2026-09-22 真机实证，缺一不可）：
     *  ① IslandBar 胶囊窗口 FLAG_KEEP_SCREEN_ON——本机（HyperOS）实测生效，会话中可见
     *     SCREEN_BRIGHT 锁 WorkSource=本应用，退出即释放（SIMULATE 短会话时序下偶发不挂，
     *     故不能单靠它）；② 本 SCREEN_BRIGHT_WAKE_LOCK——deprecated 但多 ROM 仍认，
     *     runCatching 包裹失败无害，作跨机型兜底。 */
    private var screenLock: android.os.PowerManager.WakeLock? = null
    private fun acquireScreenLock() {
        if (screenLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(android.os.PowerManager::class.java) ?: return
            screenLock = pm.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                "VoiceControl:SessionKeepScreen"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.i(TAG, "SCREEN_KEEP 会话常亮已开启")
        }
    }
    private fun releaseScreenLock() {
        runCatching {
            screenLock?.takeIf { it.isHeld }?.let {
                it.release()
                Log.i(TAG, "SCREEN_KEEP 会话常亮已释放")
            }
        }
    }

    private fun releaseAndStop(reason: String) {
        LabAssistantSession.clearRequest()
        stopLab()
        fuzzyExitRejects.clear()
        recentMotion = null
        val timing = sessionTiming
        sessionTiming = null
        // 到点先归还麦克风和亮屏锁，使用记录的写入随后进行。
        stopRequested = true
        recording = false
        stopWatchingMicrophoneMode()
        val releasedId = releaseMicrophone()
        releaseScreenLock()
        micReleaseReceipt(releasedId)
        handler.removeCallbacks(hardStopRunnable)
        handler.removeCallbacks(watchdogRunnable)
        handler.removeCallbacks(warnRunnable)
        DiagnosticsHelper.log("会话结束: $reason")
        // 飞行记录仪（v0.51.0）：每次退出严格留痕。底层日志永远记；
        // 使用记录（用户可见+随导出走）只记真实会话——带时长与延期数，「时间没到就断」一眼可辨
        if (timing != null) {
            val durSec = (SystemClock.elapsedRealtime() - timing.startedAtMs) / 1000
            val durText = if (durSec >= 60) "${durSec / 60} 分 ${durSec % 60} 秒" else "$durSec 秒"
            val confirmationText = if (timing.totalConfirmations > 0)
                " · 确认 ${timing.confirmedCount}/${timing.totalConfirmations} 次" else ""
            Log.i(TAG, "SESSION_END reason=$reason dur=${durSec}s ext=${timing.confirmedCount}/${timing.totalConfirmations}")
            val summary = "→ 会话结束：$reason（本次 $durText$confirmationText）"
            if (currentSpeechAudit != null) SessionState.lastMatch = summary else UsageLog.appendEvent(summary)
            UsageLog.flushPending() // 先保存结束原因，再清会话标记；退出不依赖后台写入。
            getSharedPreferences("app", MODE_PRIVATE).edit().remove(KEY_SESSION_ACTIVE_SINCE).apply()
        } else {
            Log.i(TAG, "SESSION_END reason=$reason（无真实会话上下文，不记使用记录）")
        }
        SessionState.phase = SessionState.Phase.IDLE   // 主页状态卡回到未启动态
        // 安全红线：麦克风立即释放，不依赖 stopSelf() → onDestroy 的异步时序。
        // recognizer/vad 的 native 释放交给 onDestroy 里的后台 teardown——
        // 必须等识别线程真正退出（decode 可能数百 ms），否则主线程此刻 release 会 use-after-free 崩溃。
        // 会话结束取消未完的重复回放，并按发起句 uid 如实写回（已派发 X/N）——
        // 退出/看门狗/锁屏/熔断全走本统一出口，写回按 uid 定位不串句
        repeatTask?.let { task ->
            repeatRunnable?.let(handler::removeCallbacks)
            repeatTask = null
            repeatRunnable = null
            task.cancel(CommandRouting.RepeatTask.CancelReason.SESSION_END)
        }
        longPressMode = false
        handler.removeCallbacks(longPressModeRunnable)
        dictationMode = false
        keyboardTarget = null
        handler.removeCallbacks(dictationTimeoutRunnable)
        VoiceControlService.hideBar()
        VoiceControlService.hideLabels()
        VoiceControlService.hideGrid()
        SessionState.status = "已释放（$reason）"
        updateNotification("已释放（$reason）")
        stopSelf()
    }

    /** 后台等待识别线程退出后释放 recognizer/vad，防 native use-after-free（Service 销毁后仍短暂存活几秒） */
    private fun teardownNativeAsync() {
        val t = recordThread
        recordThread = null
        thread(name = "voice-teardown") {
            // 同一把跨实例锁覆盖等待和释放：解码未退出时，新 Service 会在模型创建处等待。
            synchronized(initLock) {
                var interrupted = false
                while (t?.isAlive == true) {
                    try { t.join() } catch (_: InterruptedException) { interrupted = true }
                }
                if (interrupted) Thread.currentThread().interrupt()
                releaseVad()
                releaseRecognizer()
            }
            // 初始化线程的 finally 还会归还一个尚未提交的远程 session，等它把释放排队后再关 executor。
            while (initInFlight) {
                try { Thread.sleep(20L) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            val decisionInit = decisionInitThread
            if (decisionInit != null && decisionInit !== Thread.currentThread()) {
                decisionInit.interrupt()
                try {
                    decisionInit.join(AUDIO_DECISION_INIT_TIMEOUT_MS + 2_000L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                if (decisionInit.isAlive) {
                    Log.w(TAG, "AUDIO_DECISION 初始化线程未及时退出；会话 token 仍隔离，基础识别已释放")
                }
            }
            val session = audioDecisionSession
            audioDecisionSession = null
            releaseRemoteDecision(session)
            // 让队列中已排入的 SHUTDOWN 完成；不打断正在进行的 Binder 调用。
            decisionExecutor.shutdown()
        }
    }

    @Synchronized
    private fun releaseMicrophone(): Int? {
        // 2026-09-15 顺序修正（用户对照实验实锤"释放后小爱仍唤不醒直到清后台"）：
        // 先卸效果器、再停麦克风——部分底层实现中"挂着 AEC 效果的输入通道"会保持打开，
        // 原顺序（先 release 录音再卸效果器）可能让输入通道在效果器层面残留
        val retired = audioRecord
        val releasedId = retired?.audioSessionId
        audioRecord = null
        detachRecorderCallback(retired)
        detachAudioEffects()
        try { retired?.stop() } catch (_: Exception) {}
        try { retired?.release() } catch (_: Exception) {}
        return releasedId
    }

    /**
     * 麦克风释放回执（v0.55.1，用户恐惧点闭环）：释放后向系统查询「本应用名下是否仍有活跃录音」
     * （AudioManager.getActiveRecordingConfigurations，系统级视角、非自证）。
     * 结果写入诊断事件（随导出反馈带走）——"是否百分百释放干净"从口头承诺变成带时间戳的凭据；
     * 万一查到残留，立刻强制再清扫一遍并复查。触发点：每次会话结束（看门狗/退出/锁屏/用户停止）。
     */
    private fun micReleaseReceipt(releasedId: Int?, delayMs: Long = 300L) {
        if (releasedId == null || releasedId <= 0) return
        fun stillVisible() = runCatching {
            audioManager.activeRecordingConfigurations.any { it.clientAudioSessionId == releasedId }
        }.getOrNull()
        handler.postDelayed({
            when (stillVisible()) {
                false -> DiagnosticsHelper.log("麦克风释放回执：本次录音已离开系统活跃列表")
                true -> {
                    // 仅复核刚退出的录音；系统列表里可能还有电话，也可能已开始下一次会话。
                    if (audioRecord?.audioSessionId == releasedId) releaseMicrophone()
                    handler.postDelayed({
                        DiagnosticsHelper.log("麦克风二次回执：本次录音仍可见=${stillVisible()}")
                    }, 300L)
                }
                null -> DiagnosticsHelper.log("麦克风释放回执：系统查询不可用，已执行释放")
            }
        }, delayMs)
    }

    /** 释放音频前处理效果器（AEC/NS/AGC） */
    private fun detachAudioEffects() {
        runCatching { aecEffect?.release() }; aecEffect = null
        runCatching { nsEffect?.release() }; nsEffect = null
        runCatching { agcEffect?.release() }; agcEffect = null
    }

    /** 兜底清扫（v0.55.1 用户对照实验后加固）：把可能存在的全部音频引用一并释放，幂等可重复调 */
    private fun forceAudioCleanup() {
        detachAudioEffects()
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
    }

    // ===== 回声测试台（开发期专用，商用前移除）=====

    private var echoPlayer: MediaPlayer? = null
    // 硬性超时兜底：即使外部 STOP 丢失，到点也强制停，绝不无限念（深夜噪音事故教训）
    private val echoTimeoutRunnable = Runnable {
        Log.w(TAG, "ECHO_TEST 超时兜底触发，强制停止外放")
        stopEchoTest()
    }

    /** 外放 assets 里的命令词音频（USAGE_MEDIA = 与抖音同通道）；播完自动停 + 超时硬兜底 */
    private fun startEchoTest() {
        if (echoPlayer != null) return
        try {
            val afd = assets.openFd(ECHO_TEST_FILE)
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                isLooping = false   // 绝不循环：播完即停（深夜噪音事故的根本修复）
                setOnCompletionListener { stopEchoTest() }   // 自然播完也自动停
                prepare()
                start()
            }
            afd.close()
            echoPlayer = mp
            // 双重保险：超时硬兜底，即使完成回调异常也必定停
            handler.removeCallbacks(echoTimeoutRunnable)
            handler.postDelayed(echoTimeoutRunnable, ECHO_TEST_MAX_MS)
            Log.i(TAG, "ECHO_TEST_START 外放开始（单次播放，最多 ${ECHO_TEST_MAX_MS / 1000}s 自动停）")
        } catch (e: Exception) {
            Log.e(TAG, "ECHO_TEST 启动失败", e)
        }
    }

    private fun stopEchoTest() {
        handler.removeCallbacks(echoTimeoutRunnable)
        echoPlayer?.let { runCatching { it.stop() }; runCatching { it.release() } }
        echoPlayer = null
        Log.i(TAG, "ECHO_TEST_STOP 外放已停止")
    }

    // ===== 离线 ASR 测试台（开发期专用，静音，商用前移除）=====

    /**
     * 把 assets 里的 wav 直接喂给识别器，对比热词权重对数字识别的影响。
     * 完全静音、不碰麦克风、不复用会话实例（自建自释，无 native 并发风险）。
     */
    private fun runOfflineAsrTest(wavFile: String, score: Float) {
        thread(name = "asr-test") {
            Log.i(TAG, "ASR_TEST_START file=$wavFile hotwordsScore=$score")
            val rec = createRecognizer(score)
            if (rec == null) { Log.e(TAG, "ASR_TEST_FAIL 识别器创建失败"); return@thread }
            val v = createVad()
            if (v == null) { Log.e(TAG, "ASR_TEST_FAIL VAD创建失败"); runCatching { rec.release() }; return@thread }
            try {
                val samples = readWavFromAssets(wavFile)
                if (samples == null) { Log.e(TAG, "ASR_TEST_FAIL 读不到 $wavFile"); return@thread }
                Log.i(TAG, "ASR_TEST 音频已读取：${samples.size / SAMPLE_RATE}s")
                // v0.38.0 与真实识别链路同源：按当前灵敏度等级施加软件增益，离线台才能当验证器用
                val level = RecognitionSensitivity.level(applicationContext)
                val gain = RecognitionSensitivity.gain(level)
                val endpoint = EndpointInput(level) { false }
                Log.i(TAG, "ASR_TEST 灵敏度增益=${gain}×")
                if (gain != 1f) {
                    for (i in samples.indices) samples[i] = (samples[i] * gain).coerceIn(-1f, 1f)
                }
                // 模拟普通口令主路的分帧，VAD 切句后整句识别。
                val frameSize = SoftSpeech.readSize(ordinary = true, grid = false)
                var idx = 0
                while (idx < samples.size) {
                    val end = minOf(idx + frameSize, samples.size)
                    v.acceptWaveform(endpoint.detectorFrame(samples.copyOfRange(idx, end), local = true))
                    idx = end
                    drainSegments(v, rec, endpoint)
                }
                v.flush()
                drainSegments(v, rec, endpoint)
                Log.i(TAG, "ASR_TEST_END 识别完毕")
            } catch (e: Exception) {
                Log.e(TAG, "ASR_TEST_FAIL 异常", e)
            } finally {
                runCatching { v.release() }
                runCatching { rec.release() }
            }
        }
    }

    private fun drainSegments(v: Vad, rec: OfflineRecognizer, endpoint: EndpointInput) {
        while (!v.empty()) {
            val segment = v.front()
            v.pop()
            val seg = endpoint.take(segment.start, segment.samples)
            if (seg.isEmpty()) continue
            val stream = rec.createStream()
            stream.acceptWaveform(seg, SAMPLE_RATE)
            rec.decode(stream)
            val text = rec.getResult(stream).text.replace(" ", "")
            stream.release()
            Log.i(TAG, "ASR_TEST_RESULT: [$text]")
        }
    }

    /** 读 assets 里的 16-bit PCM 单声道 wav（跳过 RIFF 头），归一化为 float 采样 */
    private fun readWavFromAssets(name: String): FloatArray? {
        return try {
            val bytes = assets.open(name).use { it.readBytes() }
            // 定位 data chunk（标准 44 字节头后；有的 wav 头带额外 chunk，按标记搜）
            var dataOffset = -1
            for (i in 0 until bytes.size - 4) {
                if (bytes[i] == 'd'.code.toByte() && bytes[i+1] == 'a'.code.toByte() &&
                    bytes[i+2] == 't'.code.toByte() && bytes[i+3] == 'a'.code.toByte()) {
                    dataOffset = i + 8   // 跳过 "data" + 4 字节长度
                    break
                }
            }
            if (dataOffset < 0) return null
            val pcmLen = bytes.size - dataOffset
            val out = FloatArray(pcmLen / 2)
            for (i in out.indices) {
                val lo = bytes[dataOffset + i * 2].toInt() and 0xFF
                val hi = bytes[dataOffset + i * 2 + 1].toInt()
                out[i] = ((hi shl 8) or lo).toShort() / 32768f
            }
            out
        } catch (e: Exception) {
            Log.e(TAG, "读 wav 失败: $name", e)
            null
        }
    }

    private fun releaseRecognizer() {
        try { recognizer?.release() } catch (_: Exception) {}
        recognizer = null
    }

    private fun releaseVad() {
        try { vad?.release() } catch (_: Exception) {}
        vad = null
    }

    private fun createChannelIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "语音会话", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val tapIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("言出法随 · 会话")
            .setContentText(TestAudio.notification(this, text))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(tapIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        // 只控制会话中的文字更新。启动服务时的前台通知仍由 startForeground 直接提交。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (manager.areNotificationsEnabled()) {
                manager.notify(NOTIFICATION_ID, buildNotification(text))
            }
        } catch (e: SecurityException) {
            // 检查后仍可能被撤销权限，不能打断口令执行或会话退出。
            Log.w(TAG, "系统拒绝更新会话通知", e)
        }
    }
}

package com.voicecontrol.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.sqrt

/**
 * scripts/check_command_audio.py 的 JVM 入口。只判断动作，不连接设备或派发事件。
 * 使用应用的分帧、补听、词表和路由。模拟普通页面、编号或网格，不模拟 Android 执行结果。
 */
internal object CommandReplay {
    private val matcher = CommandMatcher.fromJson(File("app/src/main/assets/commands.json").readText())
    private var ctx = CommandRouting.UtteranceContext(false, false, false)
    private var visibleWord: String? = null
    private var reminder: SessionTiming? = null
    private val terms by lazy {
        File("app/src/main/assets/dictation_terms.tsv").useLines(block = DictationTerms::fromLines)
    }
    private fun action(text: String, check: SpeechReview.FallbackCheck? = null): String {
        if (reminder?.nextRound(text, 1, 1, true, "ordinary", "ordinary") != null) return "reset_round"
        if (text.isEmpty() || text in setOf("喂", "喂喂", "嗯", "嗯嗯", "呃", "啊", "啊啊", "哦",
                "噢", "哎", "唉", "呀", "哈", "哈哈", "嘿", "诶", "欸", "点击") ||
            CommandMatcher.isRetiredTapAlias(text)) return "-"
        if ("退出" in text) return "exit_session"
        if (text == "点击屏幕") return "tap"
        if (shouldArmDictation(text, matcher)) return "dictation"
        val match = when (val plan = CommandRouting.planCommand(text, ctx, matcher)) {
            is CommandRouting.Decision.DeleteCharacters -> return SpeechAudit.Route.from(plan).key()
            CommandRouting.Decision.InvalidDeletion -> return "-"
            is CommandRouting.Decision.Replace -> {
                if (reminder == null) return SpeechAudit.Route.from(plan).key()
                // 编辑组只用固定两字测试文本。验证实际改字结果，不把命中正则当成改字成功。
                val before = "严症"
                val edit = TextReplacement.resolve(before, plan.find, plan.replacement, before.length) {
                    terms.correct(it)
                } as? TextReplacement.Result.Change ?: return "-"
                return "replace_text:" + before.replaceRange(edit.range, edit.replacement)
            }
            is CommandRouting.Decision.DispatchCommand -> plan.match
            is CommandRouting.Decision.TapText -> {
                val target = SpokenTargetRouting.standard.resolve(text, plan, matcher) {
                    if (it == visibleWord) SilentCommandRecovery.TextTapStatus.DISPATCHED
                    else SilentCommandRecovery.TextTapStatus.NOT_FOUND
                }
                if (target.status == SilentCommandRecovery.TextTapStatus.DISPATCHED) return "tap_text"
                target.fallback?.match
            }
            is CommandRouting.Decision.LongPressText -> matcher.matchStrict(text)
            is CommandRouting.Decision.NoMatch -> matcher.matchFuzzyDetailed(text).match
            is CommandRouting.Decision.Ambiguous, CommandRouting.Decision.IgnoreGridNumber,
            CommandRouting.Decision.IgnoreNumber, CommandRouting.Decision.IgnoreAdjustment -> null
            else -> return if (ctx.gridShowing || ctx.labelsVisible && ctx.sliderNumbers.isEmpty())
                SpeechAudit.Route.from(plan).key() else plan.toString()
        } ?: return "-"
        if (check?.contradicts(match, matcher) == true ||
            matcher.negatesAction(text, match) || matcher.unsafeEditGuess(text, match) ||
            matcher.lacksVolumeEvidence(text, match) || (match.method == "pinyin_fuzzy" &&
                match.action in setOf("lock_screen", "exit_session"))) return "-"
        return if (NavigationIntentGuard.dispatch(text, match, true, true, false) { true }.dispatched)
            match.action else "-"
    }

    @JvmStatic fun main(args: Array<String>) {
        val input = DataInputStream(System.`in`.buffered())
        val output = DataOutputStream(System.out.buffered())
        val level = args.first().toInt()
        val grid = args.getOrNull(1) == "--grid"
        val labels = args.getOrNull(1) == "--labels"
        val afterSwipe = "--after-swipe" in args
        val playing = "--playback" in args
        if ("--final-reminder" in args)
            reminder = SessionTiming(1 - (SessionTiming.MAX_MINUTES * SessionTiming.MINUTE_MS - 10_000), emptyList())
        visibleWord = args.firstOrNull { it.startsWith("--target=") }?.substringAfter('=')
        val sliders = if (grid || labels) emptySet() else args.drop(1).filterNot {
            it == "--playback" || it == "--final-reminder" || it.startsWith("--target=")
        }.map { it.toInt() }.toSet()
        val page = if (grid) VoiceGrid.Page(VoiceGrid(6, 10)) else null
        if (page != null) ctx = ctx.copy(gridShowing = true, gridCellCount = page.shape.count)
        if (labels) ctx = ctx.copy(labelsVisible = true, visibleLabelCount = 40)
        if (afterSwipe) ctx = ctx.copy(lastActionPresent = true)
        if (sliders.isNotEmpty()) ctx = ctx.copy(labelsVisible = true, visibleLabelCount = sliders.max(), sliderNumbers = sliders)
        val gain = RecognitionSensitivity.gain(level)
        val gap = RecognitionSensitivity.minSilence(level)
        val window = SoftSpeech(gain, gap, true) { playing }
        val timeline = SpeechWindow()
        val references = System.getenv("VOICECONTROL_REFERENCE")?.takeIf(String::isNotBlank)?.let {
            requireNotNull(CommandAcoustics.load(File(it))) { "Invalid local speech reference" }
        }
        val frame = FloatArray(SoftSpeech.readSize(ordinary = true, grid = grid))
        val screen = Any()
        val targets = ctx.visibleLabelCount?.takeIf { it > 0 }?.let { count ->
            NumberReviewContext.Snapshot(1, "test", List(count) { "target-$it" }, sliders)
        }
        val motion = if (afterSwipe) MotionRepeat.after("swipe_up", 0, screen) else null
        val scene = SpeechScene(targets, page, screen, motion, 1, reminder?.canResetAt(1, true) == true)
        var pending: SoftSpeech.Clip? = null
        // 由生产代码决定是否需要第二段，Python 只调用本机模型，不复制判定逻辑。
        fun decode(samples: FloatArray, pad: Int): String? {
            output.writeInt(samples.size)
            output.writeInt(pad)
            samples.forEach { output.writeFloat(it) }
            output.flush()
            val size = input.readInt()
            return if (size < 0) null else String(input.readNBytes(size), Charsets.UTF_8)
        }
        with(RecognitionSensitivity) {
            for (v in listOf(gain, gap, vadThreshold(level), minSpeech(level), maxSpeech(level))) output.writeFloat(v)
        }
        output.writeInt(frame.size)
        output.flush()
        while (true) {
            when (val op = input.read()) {
                -1 -> return
                7 -> EndpointReplay.prepare(input, output, level, playing)
                0 -> { window.reset(); timeline.reset(); pending = null }
                1 -> {
                    val flags = input.readUnsignedByte()
                    var square = 0.0
                    for (i in frame.indices) {
                        frame[i] = input.readFloat()
                        square += frame[i] * frame[i]
                    }
                    timeline.push(frame, !grid)
                    pending = window.offer(frame, sqrt(square / frame.size).toFloat(), true, flags and 1 != 0) {
                        flags and 2 != 0
                    }
                    output.writeBoolean(pending != null)
                }
                2, 5, 6 -> {
                    val first = String(input.readNBytes(input.readUnsignedShort()), Charsets.UTF_8)
                    val primarySize = input.readInt()
                    val event = if (op == 6) CommandCue.fromEvent(input.readUTF()) else null
                    val clip = pending
                    pending = null
                    val review = scene.review(first, matcher, clip?.normalVolume == true)
                    val wantsWindow = review.wantsWindow(clip != null,playing)
                    var originalAudio: FloatArray? = null
                    var cue: CommandCue? = null
                    val aligned = if (op == 5 || op == 6) {
                        val start = input.readInt()
                        val samples = FloatArray(primarySize) { input.readFloat() }
                        if (event != null && primarySize <= 32000 && timeline.owns(start, samples)) cue = event
                        if (references != null && review.referenceCandidate(playing) != null &&
                            timeline.owns(start, samples)) originalAudio = samples
                        timeline.consume(start, samples, wantsWindow,!wantsWindow && review.checkLead(clip != null,playing),
                            review.onset(playing), review.checkFragment(clip != null, playing))
                    } else null
                    val vetoOnly = aligned != null && !wantsWindow
                    var proof: QuietCommand? = null
                    val second = if (playing && !vetoOnly && (!review.reviewPlayback() || primarySize == 0)) ""
                        else if (aligned != null) decode(aligned, -1).orEmpty()
                        else clip?.let { review.inspect(it, primarySize, ::decode).also { r -> proof = r.proof }.text }.orEmpty()
                    output.writeInt(0)
                    output.writeUTF(action(first))
                    output.writeUTF(second)
                    output.writeUTF(when (if (proof != null)
                            if (proof?.stillValid(matcher) { it != visibleWord } == true) SpeechReview.Choice.REVIEW
                            else SpeechReview.Choice.SKIP
                            else if (vetoOnly) review.vetoOnly(second)
                            else review.chooseDecoded(second, aligned != null, playing)) {
                        SpeechReview.Choice.SKIP -> "-"
                        SpeechReview.Choice.ORIGINAL -> {
                            val personal = review.verifyReference(references, originalAudio, playing, second)
                            val fallback = personal?.phrase ?: review.acoustic(cue, second, playing)
                            when {
                                fallback == null -> action(first, if (vetoOnly) null else review.fallbackCheck(second))
                                !scene.permits(fallback, page, targets, screen, true, 2, motion, "swipe_up", false) -> "-"
                                visibleWord == first -> action(first)
                                else -> action(fallback)
                            }
                        }
                        SpeechReview.Choice.REVIEW ->
                            if (scene.permits(second, page, targets, screen, true, 2, motion, "swipe_up", false))
                                action(second) else "-"
                    })
                }
                4 -> {
                    val text = String(input.readNBytes(input.readUnsignedShort()), Charsets.UTF_8)
                    val samples = FloatArray(input.readInt()) { input.readFloat() }
                    val filtered = SpeechFiller.reject(text, samples)
                    if (filtered) {
                        pending = null
                        timeline.discard()
                    }
                    output.writeBoolean(filtered)
                }
                else -> error("Unexpected input $op")
            }
            output.flush()
        }
    }
}

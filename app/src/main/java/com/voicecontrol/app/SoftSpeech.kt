package com.voicecontrol.app

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 只跟踪从安静底噪中升起的一小句。主 VAD 使用原样本，不拼接、不回填，
 * 主路一出结果就消费掉这句。没有主路结果时，须等静音且主路确实没有在听这句。
 * 每个识别线程独占，切换麦克风时重置。仅暂存本次说话期间的采样，绝不写文件。
 */
internal class SoftSpeech(
    private val gain: Float,
    silenceSeconds: Float,
    private val reviewPlayback: Boolean = false,
    private val mediaActive: () -> Boolean,
) {
    companion object {
        const val FRAME = 1600 // 16 kHz，100 ms
        const val SLICE = 320  // 普通口令以 20 ms 喂给主检测器，轻声判据仍按 100 ms 统计
        fun readSize(ordinary: Boolean, grid: Boolean) = if (ordinary && !grid) SLICE else FRAME
        private const val MAX_PHRASE_FRAMES = 22
        private const val INITIAL_FLOOR = .00045f
        private const val MAX_FLOOR = .0014f
        private const val NORMAL_RMS = .018f
    }

    // 保留补听的整块静音保护。少等一块会把轻声「暂停播放」断成单独的「播放」。
    private val silenceFrames = (silenceSeconds * 10).roundToInt() + 1
    private val block = FloatArray(FRAME)
    private var used = 0
    private var energy = 0f
    private var readSize = 0
    // 较慢的语速档需要更长停顿，不能因此少录半个词。仍只允许短句。
    private val frameLimit = MAX_PHRASE_FRAMES + silenceFrames
    private val buffer = FloatArray(frameLimit * FRAME)
    // 只给主路完全没出段的独立短句。记住它紧邻的低电平一块，不往主段回填。
    private val preceding = FloatArray(FRAME)
    private var hasPreceding = false
    private var localSlices = 0
    var allowRecovery = true
        set(value) {
            field = value
            if (!value) forgetPreceding()
        }
    private var floor = INITIAL_FLOOR
    private var blocked = 0
    private var frames = 0
    private var voiced = 0
    private var tail = 0
    private var attackFloor = 0f
    private var strongEnd = 0
    private var loudest = 0f
    private var softest = Float.MAX_VALUE
    private var peak = 0f
    /** 一次停顿只交出一段声音。末尾只取已收齐的样本，不等下一帧，也不取下一句。 */
    private var heardPlayback = false
    class Clip(
        val samples: FloatArray,
        private val core: Int,
        val normalVolume: Boolean,
        val playback: Boolean = false,
        val recoveredOnset: Boolean = false,
        val lead: FloatArray? = null,
    ) {
        fun initial(numbered: Boolean): FloatArray {
            val n = minOf(samples.size, core + if (numbered) FRAME else 0)
            return if (n == samples.size) samples else samples.copyOf(n)
        }
        val hasEnding get() = samples.size > core

        /** 2026-12-20 仅在首段人声检测未通过时重检已收齐的弱声，绝不改原始音频或系统增益。 */
        fun quietCheck(): FloatArray? {
            if (normalVolume || !hasEnding) return null
            var peak = 0f
            for (x in samples) peak = maxOf(peak, abs(x))
            if (!peak.isFinite() || peak < .01f || peak > .125f) return null
            val scale = minOf(6f, .25f / peak)
            return FloatArray(samples.size) { samples[it] * scale }
        }

        // 2026-12-24 夜间原声中有些擦音比元音先到，未凑够 100ms 的开口门槛。
        // 主路未出段才有前缘。两块是相邻原声，按同一倍率还原，不拼接已切好的主段。
        fun fullCheck(): FloatArray? {
            val start = lead ?: return null
            if (playback || !hasEnding || start.size != FRAME || normalVolume != recoveredOnset) return null
            var peak = 0f
            for (x in start) peak = maxOf(peak, abs(x))
            for (x in samples) peak = maxOf(peak, abs(x))
            if (!peak.isFinite() || peak < .01f || peak >= .95f) return null
            val scale = minOf(6f, .25f / peak)
            return FloatArray(start.size + samples.size) {
                (if (it < start.size) start[it] else samples[it - start.size]) * scale
            }
        }

        fun longerThanPrimary(primarySize: Int) = primarySize > 0 && core - primarySize >= 8 * SLICE
    }

    private fun forgetPreceding() {
        if (hasPreceding) preceding.fill(0f)
        hasPreceding = false
        localSlices = 0
    }

    private fun clear() {
        forgetPreceding()
        heardPlayback = false
        buffer.fill(0f, 0, frames * FRAME)
        frames = 0
        voiced = 0
        tail = 0
        strongEnd = 0
        attackFloor = 0f
        loudest = 0f
        softest = Float.MAX_VALUE
        peak = 0f
    }

    fun reset() {
        clear()
        used = 0
        energy = 0f
        readSize = 0
        block.fill(0f)
        floor = INITIAL_FLOOR
        blocked = 0
    }

    /** 响声、媒体外放或过长的句子不能从中间截出一个短口令。 */
    private fun suppress() {
        clear()
        blocked = silenceFrames
    }

    // 最后一小段还在变响，可能正在说下一个字。只检查轻声候选的停顿末端。
    private fun risingAtEnd(samples: FloatArray, noise: Float): Boolean {
        var previous = 0f
        var last = 0f
        for (i in FRAME - SLICE until FRAME) {
            previous += samples[i - SLICE] * samples[i - SLICE]
            last += samples[i] * samples[i]
        }
        val minimum = noise * gain * 1.45f
        return last > minimum * minimum * SLICE && last > previous * 1.15f * 1.15f
    }

    fun offer(
        samples: FloatArray,
        rms: Float,
        ordinary: Boolean,
        primaryReady: Boolean,
        primarySpeaking: () -> Boolean,
    ): Clip? {
        if (samples.size != readSize) {
            if (readSize != 0) reset()
            readSize = samples.size
        }
        if (!ordinary || (samples.size != FRAME && samples.size != SLICE) || !rms.isFinite()) {
            used = 0
            energy = 0f
            suppress()
            return null
        }
        if (samples.size == FRAME) return offerBlock(samples, rms, primaryReady, primarySpeaking)
        if (allowRecovery) localSlices = minOf(localSlices + 1, FRAME / SLICE)
        samples.copyInto(block, used)
        used += SLICE
        energy += rms * rms
        if (used < FRAME && !primaryReady) return null
        // 主路一旦结束立即交给识别器。补听末块仅补静音，绝不拼入上句话或下一句话。
        if (used < FRAME) block.fill(0f, used)
        val blockRms = kotlin.math.sqrt(energy / (used / SLICE))
        energy = 0f
        used = 0
        return offerBlock(block, blockRms, primaryReady, primarySpeaking)
    }

    private fun offerBlock(
        samples: FloatArray, rms: Float, primaryReady: Boolean, primarySpeaking: () -> Boolean
    ): Clip? {
        // 消除滑块倍率对环境估计的影响。开口后冻结底噪，不把用户的弱声学成背景。
        val level = rms / gain
        val noise = maxOf(.00004f, floor)
        val audible = level >= maxOf(.00013f, noise * 2)
        // 起音也属于人声。持续响声被拒绝后重新跟踪环境，避免把稳定噪声反复切成短句。
        if (frames == 0 && (!audible || blocked > 0 || noise > MAX_FLOOR))
            floor += (level - floor) * if (level < floor) .62f else .06f
        if (level >= .15f || (blocked > 0 && audible)) {
            suppress()
            return null
        }
        if (blocked > 0) {
            blocked--
            return null
        }
        if (frames == 0 && (!audible || noise > MAX_FLOOR)) {
            if (!primaryReady && localSlices == FRAME / SLICE && noise <= MAX_FLOOR) {
                samples.copyInto(preceding)
                hasPreceding = true
            } else forgetPreceding()
            return null
        }
        // 只有候选短句才查播放状态。系统状态不可用时也只保留主路。
        heardPlayback = heardPlayback || mediaActive()
        if (frames == frameLimit || heardPlayback && !reviewPlayback) {
            suppress()
            return null
        }
        for (sample in samples) peak = maxOf(peak, abs(sample))
        if (peak >= .95f) {
            suppress()
            return null
        }
        // 主路已经切好句时，沿用原来随起音强度变化的收尾判据，避免把较弱的余响
        // 再多送一帧给模型。这是本句的参考值，不再抬高环境底噪或截断下一句。
        if (frames == 0) attackFloor = maxOf(noise, floor + (level - floor) * .06f)
        samples.copyInto(buffer, frames * FRAME)
        frames++
        if (level >= maxOf(.00013f, attackFloor * 2) || frames == 1) strongEnd = frames
        if (audible) {
            loudest = maxOf(loudest, level)
            softest = minOf(softest, level)
            voiced++
            tail = 0
        } else tail++

        if (!primaryReady && (tail < silenceFrames || primarySpeaking())) return null
        // 外放只留给主路刚听见的这一句作核对，不从媒体声里独立触发指令。
        if (heardPlayback && !primaryReady) {
            clear()
            return null
        }
        // 2026-12-20 「再来一次机会」曾在「次」处被截断。保留整句，不截出动作。
        if (!primaryReady && tail == silenceFrames && risingAtEnd(samples, noise)) {
            tail = 0
            return null
        }
        // 两帧以上、明显高于背景、已有停顿。整体等比，避免削波。
        val normalVolume = loudest >= NORMAL_RMS || peak >= .28f
        val end = if (primaryReady) strongEnd else frames - tail
        val reference = if (primaryReady) attackFloor else noise
        // 2026-12-24 实测：有些发音的平均电平已经超过轻声线，主检测器却仍给不出整句。
        // 只保留前后安静、有连续发声证据的常规短句。大声、外放和已有主段保持原行为。
        val adjacent = !primaryReady && hasPreceding && !heardPlayback
        val recovered = normalVolume && adjacent && voiced in 3..16 &&
            loudest < .04f && peak < .55f && loudest >= reference * 6 && loudest > softest * 2
        val clip = if (voiced >= 2 && end >= 2 && loudest >= reference * 3.5f && end < frames &&
            (!normalVolume || primaryReady && end <= 16 || recovered)) {
            val scale = minOf(12f, .045f / (loudest * gain), .75f / peak)
            val core = (end + 1) * FRAME
            // 完整停顿末尾留出 50ms 隔离。主路有结果时保持原长度，最多解码两遍。
            val length = if (primaryReady) core else minOf(core + FRAME * 5 / 2, frames * FRAME - FRAME / 2)
            val body = FloatArray(maxOf(core, length)) { buffer[it] * scale }
            if (recovered && !SpeechFiller.voicedReply(body)) null else {
                val lead = if (adjacent) FloatArray(FRAME) { preceding[it] * scale } else null
                Clip(body, core, normalVolume, heardPlayback, recovered, lead)
            }
        } else null
        if (normalVolume && !primaryReady && clip == null) suppress() else clear()
        return clip
    }
}

/** 通用轻声口令。编号的两次辨认由 SpeechReview 单独核对，调节时只认这一屏确实有的滑块。 */
internal object SoftCommand {
    private val context = CommandRouting.UtteranceContext(false, false, false)
    private val number = Regex("[0-9零一二两三四五六七八九十百]")
    private val gridOrdinal = Regex("""第(?:[1-9][0-9]?|[一二两三四五六七八九]|[一二三四五六七八九]?十[一二三四五六七八九]?)[格个歌哥各]""")

    /** 补听失败也不影响原来的识别、退出和还麦。 */
    fun recover(original: String, matcher: CommandMatcher, sliders: Set<Int> = emptySet(), grid: VoiceGrid.Page? = null,
                decode: () -> String?): String? = runCatching {
        val first = original.replace(" ", "")
        if (!mayReview(first, matcher)) return null
        decode()?.replace(" ", "")?.takeIf { accept(it, matcher, sliders, first, grid) }
    }.getOrNull()

    fun mayReview(text: String, matcher: CommandMatcher): Boolean {
        if (text.isBlank()) return true
        if (text.length > 8 || text.contains("退出") || text.contains("继续") ||
            text.contains("不") || text.contains("别") || number.containsMatchIn(text) ||
            text in SpokenTargetRouting.standard.appNames || CommandRouting.isExplicitTextTap(text) ||
            CommandMatcher.isRetiredTapAlias(text) || RecorderControl.parse(text) != null ||
            ShortcutWords.resolve(text, true) { true } == true || shouldArmDictation(text, matcher)) return false
        return when (val plan = CommandRouting.planCommand(text, context, matcher)) {
            is CommandRouting.Decision.DispatchCommand -> plan.method == "contains" &&
                !text.contains(plan.matchedWord) && !matcher.isCustomMatch(plan.match)
            is CommandRouting.Decision.TapText, is CommandRouting.Decision.NoMatch,
            is CommandRouting.Decision.Ambiguous -> true
            else -> false
        }
    }

    fun accept(text: String, matcher: CommandMatcher, sliders: Set<Int> = emptySet(), first: String = "",
               grid: VoiceGrid.Page? = null): Boolean {
        if (text.length !in 2..12 || text.contains("退出") && text != "退出" && text != "退出会话") return false
        matcher.literal(text)?.let {
            return !matcher.isCustomMatch(it) && it.action != "text_delete" && it.action != "text_clear"
        }
        // 2026-12-16：主路完全没听到时，补听只恢复同一层可细分的完整序号。
        // 不用单个数字补猜动作，也不为点击、长按或页面编号放宽条件。
        if (grid != null && first.isEmpty() && gridOrdinal.matches(text)) {
            val zoom = GridNumberRouting.plan(text, grid.shape.count, matcher) as? CommandRouting.Decision.GridZoom
            return zoom != null && grid.canZoom(zoom.cell)
        }
        VoiceGrid.parse(text, false)?.let { return it.resolve(VoiceGrid.DEFAULT, false) != null }
        if (sliders.isNotEmpty()) SliderControl.parse(text)?.let { return it.number in sliders }
        // 2026-12-13：截断的「点」单独不点击。两条音频都听到同一字，补听有完整两音，
        // 且通过已有应用名近音规则才采纳。保留原识别文字和屏幕上同名目标的优先权。
        if (first == "点" && text.length == 2 && text.last() == '点' && matcher.literal(first) == null &&
            SpokenTargetRouting.alignsWith(text, "轻点")) {
            val tap = matcher.literal("轻点") ?: return false
            return tap.action == "tap" && !matcher.isCustomMatch(tap)
        }
        // 2026-12-13：整句「向上清扫」与「向上轻扫」同音。方向必须是原字，
        // 不把两字闲话或一个听错的方向补成操作。关屏、音量、点击、删改仍不开放。
        if (text.length < 4) return false
        val match = matcher.matchStrict(text) ?: return false
        return !matcher.isCustomMatch(match) && matcher.confirmsMotion(text, match)
    }
}

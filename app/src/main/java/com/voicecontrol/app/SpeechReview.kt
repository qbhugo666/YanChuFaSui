package com.voicecontrol.app

/** 同一句的主路和完整短句只产生一个决定。只在主路没听全时比较，绝不在操作后补做。 */
internal class SpeechReview(
    private val first: String,
    private val matcher: CommandMatcher,
    private val normalVolume: Boolean,
    private val count: Int,
    private val sliders: Set<Int>,
    private val grid: VoiceGrid.Page?,
    private val afterMotion: Boolean = false,
    finalReminder: Boolean = false,
) {
    enum class Choice { ORIGINAL, REVIEW, SKIP }
    // 第一遍只决定值得核对的种类，必须重新识别同一段语音才能采用。普通短句
    // 多取 160ms。连动词或数字的起音都丢了，还必须有切点之前的实际人声。
    enum class Onset(ms: Int, val needsLead: Boolean = false, val rate: Float = 1f, val emphasis: Float = 0f) {
        NAME(160), DELETE(240, emphasis = .92f), HIDE(160), CLEAR(200, emphasis = .92f),
        CLEAR_FIELD(160, rate = .92f), HOLD(160), HOLD_NASAL(160, emphasis = .90f),
        TAP(160), CHECK_DIGITS(160), NUMBER(320, true), REPEAT(400, true), EDIT_PREFIX(400), RESET(160),
        REPEAT_COUNT(120), RECENTS(160), MOTION(160), DIRECTION(320), OBJECT(160),
        REPEAT_SLOW(160, rate = .92f), REPEAT_FAST(160, rate = 1.08f);
        val samples = ms * 16
    }

    private val press = if (!normalVolume) GridNumberRouting.pressToCheck(first, grid, matcher) else null
    private val ordinal = !normalVolume && grid != null && first.startsWith('第') &&
        matcher.literal(first) == null &&
        GridNumberRouting.plan(first, grid.shape.count, matcher) is CommandRouting.Decision.GridZoom
    private val direct = if (grid == null && !normalVolume && first.isNotEmpty())
        matcher.literal(first)?.takeUnless { matcher.isCustomMatch(it) || it.action == "exit_session" } else null
    private val excluded = grid != null || first.length > 7 || matcher.literal(first) != null ||
        first.any { it in "不别勿" } || "退出" in first || "继续" in first || first.startsWith("执行")
    private val holdTail = !excluded && first.length in 1..2 && pinyinOf(first.takeLast(1)) == "an" &&
        !SpokenNumber.soundsLikeHold(first)
    private val checkNumbers = !excluded && count > 0
    private val partial = if (checkNumbers && first.isNotEmpty() && SpokenNumber.parse(first) == null)
        SpokenNumber.trailingNumber(first) else null
    // 短命令尾字可能保留得很清楚，开头却被截掉。只允许核对相同结尾的整句原词。
    private val tail = when {
        grid != null || first.isEmpty() || first.length > 7 -> null
        first == "播放" && !normalVolume && matcher.literal(first)?.action == "play_media" &&
            matcher.literal(first)?.let(matcher::isCustomMatch) == false -> "播放"
        excluded || CommandRouting.isExplicitTextTap(first) || first in SpokenTargetRouting.standard.appNames ||
            RecorderControl.parse(first) != null || first.startsWith("直行") -> null
        first.endsWith("格") && first.length in 2..4 && pinyinOf(first.takeLast(2)) == "wang ge" -> "网格"
        first == "滚" || first == "滑" || first == "摇" -> first
        else -> endings.firstOrNull { first.endsWith(it) }
    }

    private val general = !normalVolume && press == null && SoftCommand.mayReview(first, matcher)

    private val checkMotion = afterMotion && !normalVolume && grid == null && matcher.literal(first) == null
    private val repeatCandidate = if (checkMotion) MotionRepeat.candidate(first) else null
    private val originalRepeat = if (checkMotion && first.isNotEmpty())
        CommandRouting.extractRepeatCount(first) ?: CommandRouting.extractStructuredRepeat(first) else null

    // 只有声学复听完整听到「清空」才考虑编辑。原来的「天空」等近音本身没有删除权限。
    private val clearCandidate = !excluded && first.length in 2..5 &&
        (first.drop(1) in clearEndings && pinyinOf(first.take(1)) in clearStarts || first == "监控")
    private val levelCandidate = !excluded && first.length in 2..5 &&
        (first.endsWith("量") || first.endsWith("亮") || first.endsWith("饮料")) &&
        !first.startsWith("点击") && !first.startsWith("长按")
    private val sliderFragment = if (!excluded && sliders.isNotEmpty() && first.length in 2..5 &&
        first[0] in "第低敌地加高大少小") DigitParser.parseBareNumber(first.drop(1).removeSuffix("个")) else null

    // 只在普通模式使用，原本已听对的短句不重切。相同声音不在两个入口各执行一次。
    private val repeatRate = if (afterMotion && grid == null && first.length == 4 &&
        first.last() in "次遍" && matcher.matchStrict(first) == null &&
        first !in SpokenTargetRouting.standard.appNames && !MotionRepeat.complete(first) &&
        CommandRouting.extractRepeatCount(first) == null) MotionRepeat.recheck(first) else null

    // 单字的前面若还有很强的声音，可能只是「重置」「双击」的尾音。
    // 只能申请核实，不获得播放中补发新动作的权限。
    private val singleRemainder = !excluded && first.length == 1 &&
        (count > 0 && DigitParser.parseBareNumber(DigitParser.normalizeDigitHomophones(first)) != null ||
            matcher.matchFuzzy(first)?.let { !matcher.isCustomMatch(it) && it.matchedWord.length > 1 } == true)

    // 不能仅凭截到的「点击二」「删除五个字」忽略此前的「不要」。只有切点前确有重音才检查。
    private val checkPrefix = !excluded && (count > 0 && SpokenNumber.parse(first)?.literal == true ||
        first.startsWith("删") && CommandRouting.planTextEdit(first) is CommandRouting.Decision.DeleteCharacters)

    private val onset = when {
        // 「清除」本来是隐藏标记。与补听的「删除」冲突时，只能否决，不能擅自改为删字。
        grid == null && first == "清除" && matcher.literal(first)?.let {
            it.action == "hide_overlays" && !matcher.isCustomMatch(it)
        } == true -> Onset.HIDE
        // 只核对有明确后半句的编辑口令。必须从原声听回动词，不能直接把「一个字」当作删字。
        grid == null && matcher.literal(first) == null && !CommandMatcher.startsWithDenial(first) &&
            (countedTail.matches(first) && (count == 0 || first.endsWith('字')) ||
                first.length in 4..24 && !first.startsWith("把") &&
                "改成" in first && CommandRouting.planTextEdit("把$first") is CommandRouting.Decision.Replace) ->
            Onset.EDIT_PREFIX
        grid != null || first.length !in 2..5 || matcher.literal(first) != null -> null
        // 「屏幕截图」的前半截被切成「不」。原字带否定时不能直接执行。
        first.startsWith("不") && matcher.literal(first.drop(1))?.action == "take_screenshot" -> Onset.OBJECT
        finalReminder && !excluded && first != "重置" && first.length == 2 &&
            pinyinOf(first) in resetSounds -> Onset.RESET
        afterMotion && MotionRepeat.unclearVerb(first) && matcher.matchStrict(first) == null &&
            first !in SpokenTargetRouting.standard.appNames -> Onset.REPEAT
        afterMotion && !excluded && MotionRepeat.unclearCount(first) &&
            CommandRouting.extractRepeatCount(first) == null -> Onset.REPEAT_COUNT
        repeatRate != null -> repeatRate
        excluded || first in SpokenTargetRouting.standard.appNames -> null
        first.length == 4 && first.last() == '动' && tail == null && matcher.matchStrict(first) == null &&
            !CommandRouting.isExplicitTextTap(first) -> Onset.MOTION
        first.length == 3 && first.none { it in "上下左右" } &&
            matcher.matchStrict(first) == null && !CommandRouting.isExplicitTextTap(first) &&
            matcher.matchFuzzy(first)?.let { !matcher.isCustomMatch(it) && it.action.startsWith("swipe_") } == true ->
            Onset.DIRECTION
        // 仅有「任务」不足以打开切换器。前两音均接近时，再核对同一句的完整开头。
        tail == "任务" && first.length == 4 && matcher.matchStrict(first) == null &&
            pinyinOf(first.take(2)).split(' ').let { it.size == 2 &&
                CommandMatcher.syllableCost(it[0], "zui") <= .5 &&
                CommandMatcher.syllableCost(it[1], "jin") <= .5 } -> Onset.RECENTS
        clearCandidate -> if (first.endsWith("输入框")) Onset.CLEAR_FIELD else Onset.CLEAR
        count >= 10 && numberRemnant.matches(first) -> Onset.NUMBER
        // 只有通过同音替换才变成两位数的「点击一期」，不能抢在完整口令之前点 17。
        count > 0 && SpokenNumber.needsDigitCheck(first) -> Onset.CHECK_DIGITS
        count > 0 && SpokenNumber.uncertainTap(first) && !first.startsWith("点击") -> Onset.TAP
        first in nextRemnants || count == 0 && first == "第一个" -> Onset.NAME
        holdTail -> Onset.HOLD
        first.length == 2 && first.last() in "嗯恩摁" && first.first() in "长很嗯" -> Onset.HOLD_NASAL
        // 「未出」「没出」带否定，不能借同一个 chu 音推断删字。保留原本的轻声退出判断。
        first.length == 2 && first.first() !in "未没莫否" && !CommandRouting.isExplicitTextTap(first) &&
            pinyinOf(first.takeLast(1)) in deleteTails && matcher.matchStrict(first)?.let {
                matcher.isCustomMatch(it) || it.action !in setOf("hide_overlays", "take_screenshot")
            } != true -> Onset.DELETE
        else -> null
    }

    // 外放时只用逐采样核对过的主段复核。独立轻声片段不能代替它。
    private val primaryDuringPlayback = when (onset) {
        Onset.DELETE -> deletionSound.matches(pinyinOf(first)) && matcher.matchStrict(first) == null
        Onset.REPEAT, Onset.RECENTS, Onset.REPEAT_FAST, Onset.REPEAT_SLOW, Onset.DIRECTION -> true
        else -> false
    }

    fun onset(playing: Boolean): Onset? = if (!playing || primaryDuringPlayback) onset else null

    /** 只使用本句原始音节逐个支持的唯一候选。原字、个人绑定、其它明确口令优先。 */
    fun acoustic(cue: CommandCue?, second: String?, playing: Boolean): String? {
        if (cue == null || grid != null || first.length !in 2..4) return null
        val word = cue.word
        if (first == word || first.length != word.length || first in SpokenTargetRouting.standard.appNames ||
            matcher.matchStrict(first) != null || matcher.matchFuzzy(first)?.let(matcher::isCustomMatch) == true ||
            matcher.literal(word)?.let(matcher::isCustomMatch) == true || CommandMatcher.startsWithDenial(first) ||
            CommandRouting.isExplicitTextTap(first) || SpokenNumber.parse(first) != null ||
            SpokenNumber.ordinalTap(first) != null || SliderControl.spoken(first) != null) return null
        if (!second.isNullOrBlank() && second != word && (CommandMatcher.startsWithDenial(second) ||
                matcher.literal(second) != null || MotionRepeat.complete(second))) return null
        if (MotionRepeat.complete(word)) {
            if (!afterMotion) return null
            return when (onset) {
                Onset.REPEAT_FAST -> word.takeIf { it == "重复一次" && second == it }
                Onset.REPEAT_COUNT, Onset.REPEAT_SLOW -> word.takeIf {
                    it == "重复三次" && !playing && MotionRepeat.unclearCount(first)
                }
                else -> null
            }
        }
        if (excluded || first.any { it in "没否未莫" }) return null
        if (word == "双击") return word.takeIf { pinyinOf(first).matches(tapSound) }
        if (playing) return null
        if (word == "下一个" || word == "下一条")
            return word.takeIf { onset == Onset.NAME && first.drop(1) == it.drop(1) }
        val match = matcher.literal(word) ?: return null
        if (match.action !in cueActions) return null
        if (first.any { it in "上下左右" && it !in word }) return null
        val sounds = pinyinOf(first).split(' ')
        val expected = pinyinOf(word).split(' ')
        if (sounds.size != expected.size) return null
        val cost = sounds.indices.sumOf { CommandMatcher.syllableCost(sounds[it], expected[it]) }
        return word.takeIf { cost <= .5 * (word.length / 2) }
    }

    // 文本只限定候选范围。没有独立的整句声学证据，不得用这个候选替换口令。
    fun referenceCandidate(playing: Boolean): CommandAcoustics.Word? {
        if (grid != null || first.length !in 2..4) return null
        val word = when {
            onset == Onset.RESET -> CommandAcoustics.Word.RESET
            !playing && onset == Onset.CLEAR && first.length == 2 && first.endsWith("空") ->
                CommandAcoustics.Word.CLEAR
            // 「关注」「备注」也有相近尾音。仅靠声音相似时必须保留两节发音的证据。
            // 其它近音仍须由对齐的第二遍明确听回完整的「删除」。
            !playing && onset == Onset.DELETE && deletionVerb.matches(pinyinOf(first)) ->
                CommandAcoustics.Word.DELETE
            !excluded && first.length == 2 && pinyinOf(first).matches(tapSound) ->
                CommandAcoustics.Word.DOUBLE
            afterMotion && !playing && onset == Onset.REPEAT_COUNT && first.last() == '次' ->
                CommandAcoustics.Word.THREE
            afterMotion && onset == Onset.REPEAT_FAST && first.endsWith("一次") ->
                CommandAcoustics.Word.ONCE
            else -> return null
        }
        if (first in SpokenTargetRouting.standard.appNames || matcher.matchStrict(first) != null ||
            CommandMatcher.startsWithDenial(first) || matcher.matchFuzzy(first)?.let(matcher::isCustomMatch) == true) return null
        return word.takeUnless { matcher.literal(it.phrase)?.let(matcher::isCustomMatch) == true }
    }

    fun verifyReference(profile: CommandAcoustics?, samples: FloatArray?, playing: Boolean,
                        second: String?): CommandAcoustics.Word? {
        if (profile == null || samples == null) return null
        val word = referenceCandidate(playing) ?: return null
        if (word == CommandAcoustics.Word.ONCE && second != word.phrase) return null
        if (!second.isNullOrEmpty() && second != word.phrase &&
            (CommandMatcher.startsWithDenial(second) || matcher.literal(second) != null ||
                MotionRepeat.complete(second))) return null
        return word.takeIf { profile.confirms(it, samples,
            verifiedCount = first.endsWith("一次") && second == "重复一次") }
    }

    // 轻声检测器已保留完整短句时，优先沿用它的切分，避免破坏原本能听清的数字。
    fun wantsWindow(clipAvailable: Boolean = false, playing: Boolean = false): Boolean {
        if (playing) return primaryDuringPlayback || !clipAvailable && direct == null && reviewPlayback()
        return onset != null || levelCandidate ||
            !clipAvailable && (sliderFragment in sliders || tail != null && !normalVolume)
    }

    fun reviewPlayback() = primaryDuringPlayback || grid == null && first.length in 2..6 && !first.contains("退出") &&
        (direct != null || originalRepeat != null || !excluded && (tail != null || levelCandidate || sliderFragment in sliders))

    // 仅用来否决被截短的口令，不从更早的声音中派生点击、输入或新动作。
    // 安静时已有整句就沿用原来的完整轻声复核，不能被仅用于否决的前缀片段抢占。
    fun checkLead(clipAvailable: Boolean = false, playing: Boolean = false) =
        !(clipAvailable && !playing && general) && grid == null && !normalVolume && (direct != null && !needed() ||
        !excluded && first.length == 2 && first.all { it in '一'..'龥' } &&
            !clearCandidate && !levelCandidate && partial == null && sliderFragment !in sliders &&
            tail == null && repeatCandidate == null && originalRepeat == null)

    // 已有完整的轻声音节时沿用原补听，避免拿较短的否决片段抢掉原本清楚的「点击四」。
    fun checkFragment(clipAvailable: Boolean, playing: Boolean) =
        checkPrefix || singleRemainder && (!clipAvailable || playing)

    private fun conflictsWithWholePhrase(second: String): Boolean {
        if (second.length <= first.length || first.isEmpty() || grid != null) return false
        if (checkPrefix && second.endsWith(first) &&
            (CommandMatcher.startsWithDenial(second) || SpokenNumber.isNegated(second))) return true
        if (first.startsWith('第') && SpokenNumber.embeddedOrdinal(second)) return true
        // 第一句只剩「输入」的近音时，不从「清空输入」中截出一个进入听写的命令。
        return first.length == 2 && shouldArmDictation(first, matcher) &&
            (matcher.literal(second)?.action == "text_clear" ||
                second.startsWith("空") && matcher.literal("清$second")?.action == "text_clear")
    }

    fun vetoOnly(second: String): Choice {
        if (second.length <= first.length) return Choice.ORIGINAL
        if (conflictsWithWholePhrase(second)) return Choice.SKIP
        if (singleRemainder) {
            if (MotionRepeat.complete(second) || CommandMatcher.startsWithDenial(second)) return Choice.SKIP
            val n = DigitParser.parseBareNumber(DigitParser.normalizeDigitHomophones(first))
            if (n != null && (SpokenNumber.parse(second)?.let { !it.hold && it.number == n } == true ||
                DigitParser.parseBareNumber(second) == n)) return Choice.ORIGINAL
            val guess = matcher.matchFuzzy(first)
            return if (n == null && guess != null && matcher.matchStrict(second)?.action == guess.action)
                Choice.ORIGINAL else Choice.SKIP
        }
        if (second.endsWith(first) && direct == null && matcher.literal(second) == null) {
            // 两遍本来就是同一条完整同音口令时，只保留原判断，不从补听产生新动作。
            val same = matcher.matchStrict(first)?.takeIf { it.method == "pinyin_exact" }
            if (same == null || matcher.matchStrict(second)?.let {
                    it.method == "pinyin_exact" && it.action == same.action && !matcher.isCustomMatch(it)
                } != true) return Choice.SKIP
        }
        return if (CommandMatcher.startsWithDenial(second) && second.last() == first.last()) Choice.SKIP else Choice.ORIGINAL
    }

    fun needed(): Boolean = onset != null || press != null || holdTail || partial != null || tail != null || general ||
        repeatCandidate != null || originalRepeat != null || clearCandidate || levelCandidate || sliderFragment in sliders

    // 补听未获准直接执行时，仍可在屏幕原字查找失败后否决相互矛盾的近音猜测。
    // 不替换识别文字，不多解码一次，也不给补听结果新增执行权限。
    fun fallbackCheck(second: String?): FallbackCheck? {
        if ((!general && !singleRemainder) || excluded || grid != null || first.isBlank() || second.isNullOrBlank() ||
            first == second || second.length !in 2..8) return null
        return FallbackCheck(second, singleRemainder)
    }

    class FallbackCheck(private val second: String, private val fragment: Boolean = false) {
        fun contradicts(guess: CommandMatcher.Match, matcher: CommandMatcher): Boolean {
            if (guess.method != "pinyin_fuzzy" || guess.action == "exit_session" ||
                matcher.isCustomMatch(guess)) return false
            val strict = matcher.matchStrictDetailed(second)
            // 已有整句时不能凭单个残音猜整词动作。屏幕原字与个人口令仍然优先。
            if (fragment && guess.matchedWord.length > 1)
                return strict.ambiguous || strict.match?.action != guess.action
            if (strict.ambiguous) return false
            val other = strict.match ?: matcher.matchFuzzy(second) ?: return false
            if (other.action == guess.action || matcher.isCustomMatch(other)) return false
            return when (other.method) {
                "exact", "pinyin_exact" -> true
                // 长口令至少要有相同的两个起始字和完整长度，不用散落的字推断方向。
                "pinyin_fuzzy" -> second.length >= 4 && second.length == other.matchedWord.length &&
                    other.matchedWord.startsWith(second.take(2))
                else -> false
            }
        }
    }

    // 仅轻声普通口令。补上模型需要的安静结尾，避免把最后一个字截短；不增加真实等待。
    private val pad get() = !normalVolume && count == 0 && grid == null

    class ListenResult(val text: String?, val proof: QuietCommand? = null)

    /** Android 与电脑回放共用这个入口。按真实解码次数计数，不把未通过人声检查算成推理。 */
    fun inspect(clip: SoftSpeech.Clip, primarySize: Int,
                decode: (FloatArray, Int) -> String?): ListenResult {
        if (primarySize > 0 || grid != null || clip.playback || clip.lead == null)
            return ListenResult(listen(clip, primarySize, decode))
        var decodes = 0
        var heard: String? = null
        fun bounded(pcm: FloatArray, padding: Int): String? {
            if (decodes >= 2) return null
            val result = decode(pcm, padding) ?: return null
            decodes++
            heard = result.replace(" ", "")
            return result
        }
        val usual = if (clip.recoveredOnset) null else listen(clip, 0, ::bounded)
        if (decodes >= 2 || usual != null && choose(usual) != Choice.ORIGINAL)
            return ListenResult(usual)
        val proof = QuietCommand.recover(clip, heard, matcher, ::bounded)
        return ListenResult(proof?.phrase ?: usual, proof)
    }

    /**
     * 主路听清了就直接走原路。主路完全没出段，且短句只差一个字时，
     * 才用已经收齐的真实尾音核对。不会凭前缀补字，不追加等待或第三次解码。
     * decode 的第二个参数仅用于模型末尾补零，人声检测只检查真实样本。
     */
    fun listen(clip: SoftSpeech.Clip, primarySize: Int = 0, decode: (FloatArray, Int) -> String?): String? {
        // 主段无法对齐时，外放中的独立轻声片段不能替代它，也不白做一次解码。
        if (clip.playback && primaryDuringPlayback) return null
        // 网格只听到序号、原句却明显更长时检查有无丢掉动词。只可否决，绝不代点。
        if (ordinal || direct != null && !needed()) return if (clip.longerThanPrimary(primarySize))
            decode(clip.initial(false), 0)?.replace(" ", "") else null
        if (!needed()) return null
        val initial = clip.initial(count > 0 && grid == null)
        val heard = decode(initial, if (pad) 2400 else 0)?.replace(" ", "")
        if (heard == null) {
            // 没有出段，也没有解码过。完整尾音必须重新通过原检测器。不补猜点击、编辑或锁屏。
            if (first.isNotEmpty() || normalVolume || grid != null) return null
            val audio = clip.quietCheck() ?: return null
            val whole = decode(audio, 0)?.replace(" ", "") ?: return null
            val eligible = checkMotion && MotionRepeat.complete(whole) ||
                matcher.literal(whole)?.action in completions
            return whole.takeIf { eligible && choose(it) == Choice.REVIEW }
        }
        if (!clip.hasEnding || first.isNotEmpty() || grid != null || normalVolume ||
            heard.length !in 2..6 || matcher.literal(heard) != null || choose(heard) != Choice.ORIGINAL)
            return heard
        val repeat = checkMotion && MotionRepeat.complete(heard + "次")
        if (!repeat && !matcher.unfinished(heard, completions)) return heard
        val whole = decode(clip.samples, 0)?.replace(" ", "") ?: return heard
        if (whole.length != heard.length + 1 || !whole.startsWith(heard)) return heard
        val allowed = if (repeat) MotionRepeat.complete(whole)
            else matcher.literal(whole)?.action in completions
        return if (allowed && choose(whole) == Choice.REVIEW) whole else heard
    }

    // 外放中的普通动作也能使用之前的轻声整句，补起音要另行核对来源。
    // 识别、派发前复查、离线回放从同一入口声明来源。
    fun chooseDecoded(second: String, primaryWindow: Boolean, playing: Boolean): Choice {
        if (playing && primaryDuringPlayback && !primaryWindow) return Choice.ORIGINAL
        return choose(second, primaryWindow || playing, playing)
    }

    fun choose(second: String, aligned: Boolean = false, playing: Boolean = false): Choice {
        if (conflictsWithWholePhrase(second)) return Choice.SKIP
        if (playing && primaryDuringPlayback && !aligned) return Choice.ORIGINAL
        if (aligned && (!playing || primaryDuringPlayback) && onset != null) {
            if (first == second || second.isBlank()) return Choice.ORIGINAL
            if (matcher.literal(second)?.let(matcher::isCustomMatch) == true) return Choice.ORIGINAL
            if (CommandMatcher.startsWithDenial(second)) return Choice.SKIP
            val confirmed = when (onset) {
                // 「清除」和「删除」尾音相同。前后两个动词不一致时，不隐藏也不删字。
                Onset.HIDE -> return if (matcher.matchStrict(second)?.action == "hide_overlays")
                    Choice.ORIGINAL else Choice.SKIP
                Onset.NAME -> second == "下一个" && first.endsWith("一个") ||
                    second == "下一条" && first.endsWith("一条")
                Onset.DELETE -> second == "删除" && matcher.literal(second)?.action == "text_delete"
                Onset.EDIT_PREFIX -> when {
                    second == "把$first" -> CommandRouting.planTextEdit(second) is CommandRouting.Decision.Replace
                    second == "删$first" || second == "删除$first" || second == "删掉$first" ->
                        matcher.literal(second)?.action == "text_delete" ||
                            CommandRouting.planTextEdit(second) is CommandRouting.Decision.DeleteCharacters
                    else -> false
                }
                Onset.RESET -> second == "重置"
                Onset.CLEAR, Onset.CLEAR_FIELD -> second == (if (first == "监控") "清空" else "清" + first.drop(1)) &&
                    matcher.literal(second)?.action == "text_clear"
                Onset.HOLD, Onset.HOLD_NASAL -> SpokenNumber.soundsLikeHold(second) &&
                    matcher.matchStrict(second)?.action == "long_press"
                Onset.TAP -> (SpokenNumber.parse(second) ?: SpokenNumber.ordinalTap(second))?.let {
                    !it.hold && it.number in 1..count && it.number !in sliders
                } == true
                Onset.CHECK_DIGITS -> {
                    val other = SpokenNumber.parse(second)
                    return if (other != null && (other.hold || other.number != CommandRouting.extractTapNumber(first)))
                        Choice.SKIP else Choice.ORIGINAL
                }
                Onset.NUMBER -> teens.matches(second) && DigitParser.parseBareNumber(second)?.let {
                    it in 10..count && it !in sliders
                } == true
                Onset.REPEAT -> MotionRepeat.complete(second) && second.drop(2) == first.takeLast(2) &&
                    (first.length == 3 || second.startsWith("重复"))
                Onset.REPEAT_COUNT, Onset.REPEAT_SLOW -> second == "重复三" + first.last()
                // 有否定歧义的残句只走独立的整句声音校验。单凭两次文字不能重放。
                Onset.REPEAT_FAST -> false
                Onset.RECENTS -> second == "最近任务" && matcher.literal(second)?.action == "open_recents"
                Onset.OBJECT -> second.length > first.length && second.endsWith(first.drop(1)) &&
                    matcher.literal(second)?.action == "take_screenshot"
                Onset.MOTION, Onset.DIRECTION -> second.length == 4 && second.endsWith("滑动") &&
                    matcher.literal(second)?.action?.startsWith("swipe_") == true &&
                    first.none { it in "上下左右" && it !in second }
            }
            if (confirmed) return Choice.REVIEW
            // 不能借补听把「删除」换成截图或把语气音当作其它指令。
            return Choice.ORIGINAL
        }
        if (!playing && !aligned && general && checkLead() && vetoOnly(second) == Choice.SKIP) return Choice.SKIP
        val result = decide(second, aligned)
        if (!playing || result != Choice.REVIEW) return result
        if (!aligned || direct != null || !reviewPlayback()) return Choice.ORIGINAL
        val step = SliderControl.parse(second)
        if (step != null) return if (step.number == sliderFragment && step.number in sliders &&
            first.first() != '第') Choice.REVIEW else Choice.ORIGINAL
        val action = matcher.literal(second)?.action ?: return Choice.ORIGINAL
        if (action !in completions && action !in volumeActions) return Choice.ORIGINAL
        // 方向和目标必须在第一遍也有证据。只有「滑动」「点的量」不补猜方向。
        val axis = second.firstOrNull { it in "上下左右" }
        // 「又移光标」与「右移光标」已严格同音且同一动作，保留原来的判断。
        if (axis != null && axis !in first && matcher.matchStrict(first)?.let {
                it.method == "pinyin_exact" && it.action == action
            } == true) return Choice.ORIGINAL
        if (axis != null && (axis !in first || first.any { it in "上下左右" && it != axis })) return Choice.SKIP
        if (first.length < 3 || action in volumeActions && first.first() !in second.take(2)) return Choice.ORIGINAL
        return if (second.endsWith(first) || second.take(2) == first.take(2) ||
            (axis != null && first.endsWith(second.takeLast(2)))) Choice.REVIEW else Choice.ORIGINAL
    }

    private fun decide(second: String, aligned: Boolean): Choice {
        if (second.isBlank() || first == second) return Choice.ORIGINAL
        // 主路漏掉开头的否定时只阻止原动作，绝不据此改做其他动作。
        if (direct != null && second.endsWith(first) &&
            matcher.negatesAction(second, direct.copy(method = "contains"))) return Choice.SKIP
        // 弱声短句的开头也可能是「不要」。两遍结尾一致时，整句否定能否决截断的近音动作。
        // 不从否定句提取任何操作，不拦退出、个人口令或网格。
        if (grid == null && first.length >= 2 && second.length > first.length &&
            second.last() == first.last() && CommandMatcher.startsWithDenial(second)) {
            val guess = matcher.matchStrict(first) ?: matcher.matchFuzzy(first)
            if (guess != null && guess.action != "exit_session" && !matcher.isCustomMatch(guess))
                return Choice.SKIP
        }
        if (ordinal && grid != null) {
            val other = GridNumberRouting.plan(second, grid.shape.count, matcher)
            return if (other is CommandRouting.Decision.GridTapCell ||
                other is CommandRouting.Decision.GridLongPress || other is CommandRouting.Decision.IgnoreGridNumber)
                Choice.SKIP else Choice.ORIGINAL
        }
        if (press != null && grid != null) {
            return if (GridNumberRouting.conflicts(press, second, grid, matcher)) Choice.SKIP else Choice.ORIGINAL
        }
        if (matcher.literal(second)?.let(matcher::isCustomMatch) == true) return Choice.ORIGINAL
        // 主路没有出段时，轻声整句仍要经过同样的动词、方向和现场编号检查。
        if (first.isEmpty() && !normalVolume && grid == null) {
            if (sliders.isNotEmpty() && SliderControl.spoken(second)?.number in sliders) return Choice.REVIEW
            if (matcher.volumePhrase(second) != null) return Choice.REVIEW
        }
        if (clearCandidate) {
            return if (aligned && second == "清" + first.drop(1) && matcher.literal(second)?.action == "text_clear")
                Choice.REVIEW else Choice.ORIGINAL
        }
        if (levelCandidate) {
            val action = matcher.literal(second)?.action
            val direction = matcher.volumePhrase(first)
            if (direction != null && action in volumeActions && direction != action) return Choice.SKIP
            if (action in volumeActions && second.endsWith("音量") &&
                (first.length >= 3 || first == "音量") && !first.startsWith("点按")) {
                if (first.startsWith("降") && action != "volume_down" ||
                    first.startsWith("增") && action != "volume_up") return Choice.SKIP
                return Choice.REVIEW
            }
        }
        if (sliderFragment in sliders) {
            val step = SliderControl.parse(second)
            if (step != null && step.number == sliderFragment) {
                val rising = first[0] in "加高大"
                return if (step.increase == rising) Choice.REVIEW else Choice.SKIP
            }
        }
        if (originalRepeat != null && ("重复" in second || "再来" in second) &&
            (second.any { it in "不别勿吗嘛呢？?" } || "意思" in second)) return Choice.SKIP
        if (repeatCandidate != null && MotionRepeat.agrees(repeatCandidate, second)) return Choice.REVIEW
        if (originalRepeat != null && MotionRepeat.complete(second) &&
            originalRepeat != CommandRouting.extractRepeatCount(second)) return Choice.SKIP
        if (tail != null && second.endsWith(tail) && second.length > tail.length) {
            val action = matcher.literal(second)?.action
            if (action in completions && (tail != "播放" || action == "pause_media") &&
                first.none { it in "上下左右" && it !in second }) return Choice.REVIEW
        }
        if (partial != null || checkNumbers && first.isEmpty()) {
            if (SpokenNumber.isNegated(second) || SpokenNumber.isOrdinalOrClock(second)) return Choice.SKIP
            // 轻声「重复五次」有时只剩「五四」。两次辨认的动作不同，不能按 54 号。
            if (partial != null && ("重复" in second || "再来" in second ||
                    CommandRouting.extractStructuredRepeat(second) != null)) return Choice.SKIP
            val target = SpokenNumber.parse(second)
            if (target != null) {
                // 补听独自听到时必须是原字。两遍都有编号时必须一致，不把 2 改成 12。
                if (target.number !in 1..count || target.number in sliders ||
                    partial != null && partial != target.number) return Choice.SKIP
                if (target.literal || partial != null) return Choice.REVIEW
            }
            if (partial != null) {
                // 无效编号与另一个不同的近音编号冲突时不改变目标，也不派发不存在的编号。
                if (partial !in 1..count && second.startsWith("点击") &&
                    SpokenNumber.parse(DigitParser.normalizeDigitHomophones(second)) != null) return Choice.SKIP
                if (second.length == 2 && pinyinOf(second) == "dian ji") return Choice.SKIP
                if (partial in 1..count && partial !in sliders && SpokenNumber.confirmedHold(second, partial))
                    return Choice.REVIEW
                if (second.startsWith("长按") || second.startsWith("按住") ||
                    SpokenNumber.soundsLikeHold(second.take(2))) return Choice.SKIP
                return Choice.ORIGINAL
            }
        }
        // 「答案」「文案」只能引发核对，不能直接替用户进入长按。只进入待命，不代点。
        if (holdTail && SpokenNumber.soundsLikeHold(second)) {
            val hold = matcher.matchStrict(second)
            if (hold?.action == "long_press" && !matcher.isCustomMatch(hold)) return Choice.REVIEW
        }
        return if (general && SoftCommand.accept(second, matcher, sliders, first, grid))
            Choice.REVIEW else Choice.ORIGINAL
    }

    private companion object {
        val cueActions = setOf("tap", "long_press", "go_back", "go_home", "open_recents", "show_labels",
            "show_grid", "hide_overlays", "show_notifications", "show_quick_settings", "volume_up", "volume_down",
            "swipe_left", "swipe_right", "swipe_up", "swipe_down")
        val clearEndings = setOf("空", "空输入", "空输入框")
        val clearStarts = setOf("qing", "xing", "tian", "qin", "ting", "jin", "jing", "jian")
        val countedTail = Regex("[0-9一二两三四五六七八九十]{1,3}(?:个字?|字)")
        val resetSounds = setOf("chong zhi", "zhong zhi", "tong zhi")
        val tapSound = Regex("(?:zh|sh|g|z)uan[g]? ji")
        val nextRemnants = setOf("再一个", "再一条", "这一个", "这一条")
        val deleteTails = setOf("chu", "shu", "zhu", "tu")
        val deletionSound = Regex("(?:[a-z]+ng? tu|(?:sh?|f)[ae]ng? chu)")
        val deletionVerb = Regex("(?:sh?|f)[ae]ng? chu")
        val teens = Regex("十[一二三四五六七八九]?")
        val numberRemnant = Regex("[嗯十]嗯")
        val volumeActions = setOf("volume_up", "volume_down")
        val endings = listOf("切换器", "光标", "轻扫", "滑动", "滚动", "摇移", "编号", "数字", "标签",
            "通知栏", "通知中心", "控制中心", "任务")
        val completions = setOf("open_recents", "text_cursor_left", "text_cursor_right",
            "swipe_up", "swipe_down", "swipe_left", "swipe_right",
            "nudge_up", "nudge_down", "nudge_left", "nudge_right", "hide_grid",
            "show_labels", "show_notifications", "show_quick_settings", "pause_media")
    }
}

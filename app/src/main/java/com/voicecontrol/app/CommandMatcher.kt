package com.voicecontrol.app

import net.sourceforge.pinyin4j.PinyinHelper
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType
import org.json.JSONObject

/** 汉字转拼音（无声调、小写、空格分隔音节；非汉字原样保留）。v0.55.12 起公开，供听写触发判定共用；实例与 companion 共用。 */
fun pinyinOf(s: String): String {
    val format = HanyuPinyinOutputFormat().apply {
        caseType = HanyuPinyinCaseType.LOWERCASE
        toneType = HanyuPinyinToneType.WITHOUT_TONE
        vCharType = HanyuPinyinVCharType.WITH_V
    }
    val sb = StringBuilder()
    for (ch in s) {
        if (ch.isWhitespace()) { sb.append(' '); continue }
        val arr = try {
            PinyinHelper.toHanyuPinyinStringArray(ch, format)
        } catch (e: Exception) { null }
        if (arr != null && arr.isNotEmpty()) sb.append(arr[0]) else sb.append(ch)
        sb.append(' ')
    }
    return sb.toString().trim()
}

/**
 * 命令匹配层：把语音识别结果纠正到命令词表。
 *
 * 匹配优先级（从高到低，命中即取最高分）：
 *   1. exact         —— 原文与命令/别名完全一致
 *   2. contains      —— 互相包含（治「向右滑动一下」「向右滑」这类多字/漏字）
 *   3. pinyin_exact  —— 拼音完全一致（治同音字，如「华动」→「滑动」）
 *   4. pinyin_fuzzy  —— 拼音音节级编辑距离，距离越小分越高（治近音、个别音节听错）
 *
 * 纯 Kotlin、无 Android 依赖，可做 JVM 单元测试（阶段一：测试基建）。
 * 用 [fromJson] 从 commands.json 文本构建；Android 端由调用方读 assets 后传入。
 */
class CommandMatcher private constructor(
    private val entries: List<Entry>,
    private val customWords: Set<String> = emptySet(),
) {
    data class Entry(
        val id: String,
        val action: String,
        val group: String,
        val word: String,
        val pinyin: String,
    ) {
        // 词表和自定义绑定加载时拆一次。随匹配器一起替换，不缓存用户说过的话。
        internal val sounds = syllables(pinyin)
    }

    data class Match(
        val id: String,
        val action: String,
        val group: String,
        val matchedWord: String,
        val method: String,
    )

    /**
     * matchStrict 的明细结果（2026-09-28 M2 统一候选语义）：把「无候选」与「同分歧义」
     * 从共用 null 里拆开——match==null 且 ambiguous=false 是没匹配到；ambiguous=true 是
     * 同分、同长度却指向不同动作的明确冲突（如整句同时 contains「显示网格」与「隐藏网格」），
     * 调用方不得再交给文字点击/拼音模糊重新猜（旧链路会兜成一个动作，等于替用户拍板）。
     * 用户自定义绑定（customWords）不受歧义判定压制——同分自定义优先是既有显式规则（v0.39.0）。
     */
    data class StrictOutcome(val match: Match?, val ambiguous: Boolean, val tiedWords: List<String> = emptyList())

    /** 自定义绑定可能复用标准命令的id/group，归属必须查实际绑定词集合。 */
    internal fun isCustomMatch(match: Match): Boolean = match.matchedWord in customWords

    // 2026-12-13：识别线程会去掉空格，词表带有「打开 App 切换器」。两端用同一个键。
    // 词表只在加载时建一次索引。自定义绑定在前，同词竞争的内置动作不按排列顺序猜。
    private val literalCommands = entries.groupBy { spokenKey(it.word) }.mapNotNull { (key, group) ->
        val first = group.first()
        if (first.word !in customWords && group.any { it.action != first.action }) null
        else key to Match(first.id, first.action, first.group, first.word, "exact")
    }.toMap()

    private fun spokenKey(text: String) = text.replace(" ", "").lowercase()
    internal fun literal(text: String): Match? = literalCommands[spokenKey(text)]

    /** 只决定是否值得再听句尾，永远不能凭前半句派发。 */
    internal fun unfinished(text: String, allowed: Set<String>): Boolean =
        literalCommands.any { (word, match) ->
            word.length == text.length + 1 && word.startsWith(text) &&
                match.action in allowed && !isCustomMatch(match)
        }

    // 「向右摇椅」先命中短别名「右摇」。补听要核对整句的音与方向，不能只看短别名。
    internal fun confirmsMotion(text: String, match: Match): Boolean {
        if (!match.action.startsWith("swipe_") && !match.action.startsWith("nudge_")) return false
        val heard = pinyinOf(text)
        return entries.any { entry ->
            val word = entry.word
            entry.action == match.action && word !in customWords && word.length == text.length &&
                word.startsWith(text.take(2)) && entry.pinyin == heard &&
                word.indices.count { word[it] != text[it] } == 1
        }
    }

    /** 否定和丢首字的「要+口令」不执行；「我要返回」「别的页面，请锁屏」和个人绑定不受影响。 */
    internal fun negatesAction(text: String, match: Match): Boolean {
        if (match.action == "exit_session" || isCustomMatch(match)) return false
        if (match.method == "pinyin_fuzzy") {
            if (!startsWithDenial(text)) return false
            // 区分多出的否定词和动词首音被替换。「别清楚」去掉“别”仍是清除的
            // 完整同音，而「别个屏」仅首音与“截个屏”相近，“个屏”本身不是口令。
            val word = match.matchedWord
            val sameVerbPosition = text.startsWith('别') && text.length == word.length &&
                text.length >= 3 && text.drop(1) == word.drop(1) &&
                syllableCost("bie", pinyinOf(word.take(1))) == .5
            return !sameVerbPosition || matchStrict(text.drop(1))?.method in setOf("exact", "pinyin_exact")
        }
        if (match.method != "contains") return false
        val word = match.matchedWord
        val start = text.lastIndexOf(word).let {
            if (it < 0 && match.action == "hide_grid" && text.endsWith(word.takeLast(3))) text.length - 3 else it
        }
        // 轻声的「不要」「别」可能只剩「要」「也」。整句和自定义说法仍优先。
        if (start == 1 && text[0] in "要也" && text.endsWith(word)) return true
        if (start <= 0) return false
        val before = text.substring(0, start).trimEnd()
        return negativePrefix.containsMatchIn(before.removeSuffix("打开").trimEnd()) ||
            match.action == "play_media" && before.endsWith("正在")
    }

    // 听到「别星空」「星空」时，不能只靠宽松近音就把输入框清空。
    internal fun unsafeEditGuess(text: String, match: Match): Boolean {
        if (isCustomMatch(match)) return false
        // 「夜清空」可能是「别清空」漏听了声母。「清空购物车」也不是清空输入框。
        if (match.action == "text_clear")
            return match.method != "exact" && !clearRequest.matches(text)
        if (match.action != "text_delete" || match.method == "exact") return false
        // 包含「删除」可能是在说文件、消息或全部内容。只允许完整的退格口令
        // 加上礼貌用语，数量沿用整句编辑规则，不能退化成删一个字。
        if (match.method == "contains") {
            val body = backspaceRequest.matchEntire(text.trim())?.groupValues?.get(1) ?: return true
            if (body == match.matchedWord) return false
            return (CommandRouting.planTextEdit(body) as? CommandRouting.Decision.DeleteCharacters)?.count != 1
        }
        if (CursorExecutionGuard.parameterized(text)) return true
        return match.method == "pinyin_fuzzy" &&
            (text.contains("不") || text.contains("别") || text.contains("勿") || text.none { it in match.matchedWord })
    }

    private val clearRequest = Regex("""(?:请|麻烦)?(?:帮我|给我)?(?:全部|直接)?清空(?:输入框?|文字|内容)?(?:一下|吧)?[。！!]?""")
    private val backspaceRequest = Regex("""(?:请|麻烦)?(?:帮我|给我)?(?:再|直接)?(.+?)(?:一下)?吧?[。！!.]?""")

    // 必须完整听到调节方向和后两个音节。「饮料」和「音量」只差最后的韵母。
    // 普通听写不会经过此处。单独的「饮料」或只剩「点的量」不能推测方向。
    internal fun volumePhrase(text: String): String? {
        if (text.length != 4) return null
        val word = text.take(2) + "音量"
        val match = literal(word) ?: return null
        if (isCustomMatch(match) || match.action != "volume_up" && match.action != "volume_down") return null
        val tail = pinyinOf(text.takeLast(2))
        return match.action.takeIf { tail == "yin liang" || tail == "yin liao" }
    }

    // 近音兜底不能只靠“一点”就调节音量，例如「网格稀一点」截断后的「和心一点」。
    internal fun lacksVolumeEvidence(text: String, match: Match): Boolean {
        if (match.method != "pinyin_fuzzy" || isCustomMatch(match)) return false
        return when (match.action) {
            "volume_mute" -> text.startsWith("声音") && text.none { it in "静关" }
            "volume_up", "volume_down" -> text.none { it in "音声量大小增减" } && volumePhrase(text) != match.action
            else -> false
        }
    }

    /** 整词精确命中（v0.57.12）：折叠后与命令词/别名**完全相等**才算（contains/拼音不算）。
     *  用途：在册命令优先级判定——听写触发容错不得劫持正式命令（用户点破「删除被听写抢走太蠢」）。
     *  例：「删除」exact 命中 text_delete → 永远按删除命令走；「输入」不是词表词 → 不拦听写 */
    fun matchExact(text: String): Match? {
        if (isRetiredTapAlias(text)) return null
        val t = collapseDoubled(text.trim())
        if (t.isEmpty()) return null
        return literal(t)
    }

    /** 精确匹配：exact / contains / pinyin_exact（可靠，最优先）。匹配不到返回 null。
     *  同分歧义（详见 [matchStrictDetailed]）也返回 null——兼容旧调用方；需要区分
     *  「无候选」与「歧义」的调用方（路由层）请用明细版。 */
    fun matchStrict(text: String): Match? {
        val outcome = matchStrictDetailed(text)
        return if (outcome.ambiguous) null else outcome.match
    }

    fun matchStrictDetailed(text: String): StrictOutcome {
        if (isRetiredTapAlias(text)) return StrictOutcome(null, false)
        val t = collapseDoubled(text.trim())
        if (t.isEmpty() || objectOnly(t)) return StrictOutcome(null, false)
        val tp = pinyinOf(t)

        var best: Match? = null
        var bestScore = 0
        var bestLength = 0
        var ambiguousBest = false
        val tied = mutableSetOf<String>()

        for (e in entries) {
            val score: Int
            val method: String
            when {
                t == e.word -> { score = 100; method = "exact" }
                // 「闭网格」和「封闭网格」有明确的关闭语义，短别名「网格」不能反向打开。
                e.action == "hide_grid" && e.word !in customWords && t.endsWith("网格") && t.length >= 3 &&
                    e.word.length >= 4 && t.endsWith(e.word.takeLast(3)) -> { score = 90; method = "contains" }
                t.contains(e.word) && e.word.length >= 2 -> { score = 90; method = "contains" }
                // 终止会话的动作必须带动词。仅说「手机」「会话」不能从别名补出「锁上」「退出」。
                e.word.contains(t) && t.length >= 2 && (e.word in customWords || when (e.action) {
                    "lock_screen" -> t.startsWith("锁") || t.startsWith("熄")
                    "exit_session" -> t.startsWith("退出")
                    else -> true
                }) -> { score = 88; method = "contains" }
                tp == e.pinyin -> { score = 80; method = "pinyin_exact" }
                else -> continue
            }
            // 自定义绑定不进歧义判定：同分自定义优先是用户显式意图（v0.39.0 既有规则）
            val isCustom = e.word in customWords
            when {
                score > bestScore || (score == bestScore && e.word.length > bestLength) -> {
                    bestScore = score
                    bestLength = e.word.length
                    best = Match(e.id, e.action, e.group, e.word, method)
                    ambiguousBest = false
                    tied.clear()
                }
                score == bestScore && e.word.length == bestLength && best != null && !isCustom &&
                    best.action != e.action && best.matchedWord !in customWords -> {
                    // 同级、同长度却指向相反动作时不按 JSON 排列顺序猜一个。
                    // 2026-09-28 从 contains(90) 一档推广到全部同级（exact 除外不可能重复；
                    // pinyin_exact 同音不同动作同理是明确冲突）
                    ambiguousBest = true
                    tied.add(best.matchedWord); tied.add(e.word)
                }
            }
        }
        return if (ambiguousBest) StrictOutcome(null, true, tied.toList()) else StrictOutcome(best, false)
    }

    /** 模糊匹配：拼音音节级编辑距离（兜底纠错，仅在精确匹配和文字点击都未命中时用）。
     *  同分且指向不同动作=明确歧义 → 返回 null（2026-09-29 收尾项2：旧实现按词表顺序
     *  取第一个，等于替用户猜动作）；需要区分「无候选/歧义」的调用方用 [matchFuzzyDetailed] */
    fun matchFuzzy(text: String): Match? {
        val outcome = matchFuzzyDetailed(text)
        return if (outcome.ambiguous) null else outcome.match
    }

    /** 模糊匹配明细（2026-09-29）：同分、不同动作、双方都非自定义绑定 → Ambiguous
     *  （自定义豁免：同分自定义优先是 v0.39.0 既有显式规则）；同分同动作=别名等价，取先出现者 */
    fun matchFuzzyDetailed(text: String): StrictOutcome {
        if (isRetiredTapAlias(text)) return StrictOutcome(null, false)
        val t = collapseDoubled(text.trim())
        // 一句「放大图片」被切成「放大」和「点」时，残字不能再模糊补一次屏幕点击。
        // 用户显式绑定「点」仍会在严格匹配阶段触发。
        if (t.isEmpty() || t == "点" || objectOnly(t)) return StrictOutcome(null, false)
        val tp = pinyinOf(t)
        val query = PinyinQuery(tp)

        var best: Match? = null
        var bestScore = -1.0
        var ambiguousBest = false
        val tied = mutableSetOf<String>()

        for (e in entries) {
            val d = query.distance(e.sounds)
            if (d < 0) continue
            val score = 70 - d * 10
            val isCustom = e.word in customWords
            when {
                score > bestScore -> {
                    bestScore = score
                    best = Match(e.id, e.action, e.group, e.word, "pinyin_fuzzy")
                    ambiguousBest = false
                    tied.clear()
                }
                score == bestScore && best != null -> {
                    if (e.action != best.action) {
                        if (best.matchedWord in customWords) {
                            // 已持有自定义候选：自定义优先，保持
                        } else if (isCustom) {
                            // 自定义候选替换标准候选（用户显式意图压过歧义）
                            best = Match(e.id, e.action, e.group, e.word, "pinyin_fuzzy")
                            ambiguousBest = false
                            tied.clear()
                        } else {
                            ambiguousBest = true
                            tied.add(best.matchedWord); tied.add(e.word)
                        }
                    }
                    // 同分同动作 = 同一动作的别名等价，保持先出现者（合并语义）
                }
            }
        }
        // 退役词保留为“拒绝执行”的比较对象：不能删掉竞争候选后，反而执行原来歧义的其他动作。
        // 同分且仍为轻点，保留轻点自身原有容错；原来更接近退役词的结果则不执行。
        if (best != null && best.matchedWord !in customWords) {
            // 两字命令不能凭一个完全相同的音节补出另一个无关音节。
            // 「双」决定点击次数，必须保留声母或韵母的有效线索。保留历史「撞击」的 uang 韵。
            if (!ambiguousBest && t.length == 2 && best.matchedWord.length == 2) {
                if (best.action == "double_tap" && !tp.substringBefore(' ').endsWith("uang"))
                    return StrictOutcome(null, false)
                if (best.action == "go_back") {
                    val heard = tp.split(' ')
                    val target = pinyinOf(best.matchedWord).split(' ')
                    // 「回」的 u 介音会被写成 w。前一音完整时保留这种弱起音，不改全局拼音距离。
                    val glide = heard.size == 2 && target.size == 2 && target[1] == "hui" &&
                        target[0] == heard[0] && heard[1].startsWith('w')
                    if (heard.size != 2 || target.size != 2 ||
                        !glide && heard.indices.any { syllableCost(heard[it], target[it]) > .5 })
                        return StrictOutcome(null, false)
                }
            }
            // 「通知栏」末尾也需要读音证据，防止日常称呼被当成拉开面板。
            if (!ambiguousBest && best.action == "show_notifications" && t.length == 3 &&
                best.matchedWord.length == 3 &&
                syllableCost(tp.substringAfterLast(' '), pinyinOf(best.matchedWord.takeLast(1))) > .5)
                return StrictOutcome(null, false)
            // 「我有天」只和「往右滑」的方向同音。缺少滑/滚的证据时不能靠中间一个音滑屏。
            if (!ambiguousBest && best.action.startsWith("swipe_") && t.length == 3 &&
                best.matchedWord.length == 3 && best.matchedWord.startsWith("往")) {
                val heard = tp.split(' ')
                val verb = pinyinOf(best.matchedWord.takeLast(1))
                if (heard.size != 3 || heard.last() != verb &&
                    (heard.first() !in setOf("wang", "xiang") || syllableCost(heard.last(), verb) > .5))
                    return StrictOutcome(null, false)
            }
            // 「屏幕」是操作对象。仅这两个字不能表示返回主屏幕。
            if (!ambiguousBest && best.action == "go_home" && t.endsWith("屏幕") &&
                !pinyinOf(t.dropLast(2)).endsWith("zhu") && !t.startsWith("回"))
                return StrictOutcome(null, false)
            // 动词或对象中，至少有一组的两个音节都对得上声母或韵母。
            // 保留「现思万格」的近音，拒绝仅首尾碰巧同音的「饮料价格」。
            if (!ambiguousBest && (best.action == "hide_grid" || best.action == "show_grid") &&
                best.matchedWord.length == 4 && t.length == 4) {
                val heard = tp.split(' ')
                val target = pinyinOf(best.matchedWord).split(' ')
                if (heard.size == 4 && target.size == 4) {
                    fun close(i: Int) = syllableCost(heard[i],target[i]) <= .5
                    if (!(close(0) && close(1) || close(2) && close(3))) return StrictOutcome(null,false)
                }
            }
            // 「重置密码」曾被听成「同置密码」。四个字不能只靠前两个音就下拉系统面板。
            if (!ambiguousBest && (best.action == "show_notifications" || best.action == "show_quick_settings") &&
                best.matchedWord.length == 4 && t.length == 4) {
                val heard = tp.split(' ')
                val target = pinyinOf(best.matchedWord).split(' ')
                if (heard.size == 4 && target.size == 4 && (2..3).all { syllableCost(heard[it], target[it]) > .5 })
                    return StrictOutcome(null, false)
            }
            // 仅靠末尾的「任务」不应切换应用。至少听清「最近」或「后台」里的一个音节。
            if (!ambiguousBest && best.action == "open_recents" && t.endsWith("任务") &&
                pinyinOf(t.dropLast(2)).split(' ').none { it in setOf("zui", "jin", "hou", "tai") })
                return StrictOutcome(null, false)
            // 独立的「长安」可以是长按的同音词。前面还有其他话时，不能拿这个地名猜操作。
            if (!ambiguousBest && best.action == "long_press" && t.length > 2 &&
                SpokenNumber.soundsLikeHold(t.takeLast(2)) && !t.endsWith("长按"))
                return StrictOutcome(null, false)
            val retiredDistance = query.distance(retiredSounds)
            val retiredScore = 70 - retiredDistance * 10
            if (retiredDistance >= 0 && (retiredScore > bestScore ||
                    (retiredScore == bestScore && best.action != "tap"))) {
                return StrictOutcome(null, false)
            }
        }
        return if (ambiguousBest) StrictOutcome(null, true, tied.toList()) else StrictOutcome(best, false)
    }

    /** 提取所有热词（命令词 + 别名，去重、长词优先），供识别引擎做 contextual biasing */
    fun hotwords(): List<String> {
        return entries.map { it.word }.distinct().sortedByDescending { it.length }
    }

    /**
     * 指令撞车检查（v0.42.0 常用词准入）：候选词若与任何指令词/别名发音相近（拼音模糊距离达标），
     * 返回撞车的指令词；无撞车返回 null。用于把「能抢指令的常用词」挡在准入门外——
     * 例：「话动」撞「滑动」。纯比对，无副作用，JVM 可测。
     */
    fun commandCollision(word: String): String? {
        val query = PinyinQuery(pinyinOf(word))
        var best: String? = null
        var bestDist = Double.MAX_VALUE
        for (e in entries) {
            val d = query.distance(e.sounds)
            if (d >= 0 && d < bestDist) {
                bestDist = d
                best = e.word
            }
        }
        return best
    }

    // 同时是「前往主屏幕」和「屏幕截图」的一部分。单独的宾语不能决定动作。
    // 保留页面文字和自定义绑定，严格、模糊两个入口都不能擅自补动词。
    private fun objectOnly(text: String) = text == "屏幕" && literal(text) == null

    /**
     * 每句话只拆一次音节、分配一行距离表。工作区属于本次查询，不能由识别和界面线程共享。
     * 计分沿用 v0.57.9 的声韵半分规则，例如「经变」和「轻点」各差半分，合计 1 分。
     */
    internal class PinyinQuery(pinyin: String) {
        private val heard = syllables(pinyin)
        private val row = DoubleArray(heard.size + PINYIN_FUZZY_MAX_DIST + 1)

        fun distance(target: List<Pair<String, String>>): Double {
            // 长度差是距离下界。通过这项检查的目标一定能放入 row。
            if (heard.isEmpty() || target.isEmpty() ||
                kotlin.math.abs(heard.size - target.size) > PINYIN_FUZZY_MAX_DIST) return -1.0
            for (j in 0..target.size) row[j] = j.toDouble()
            for (i in 1..heard.size) {
                var diagonal = row[0]
                row[0] = i.toDouble()
                for (j in 1..target.size) {
                    // 旧表只取上方和左上方。不能加左方或对调两串，会改变可执行的口令。
                    val above = row[j]
                    row[j] = minOf(above + 1.0, diagonal + syllableCost(heard[i - 1], target[j - 1]))
                    diagonal = above
                }
            }
            val dist = row[target.size]
            val maxLen = maxOf(heard.size, target.size)
            return if (dist <= PINYIN_FUZZY_MAX_DIST && dist / maxLen <= PINYIN_FUZZY_THRESHOLD) dist else -1.0
        }
    }

    companion object {
        // 近音匹配可能跳过开头的「别」。与原声复核共用这一道检查。
        private val denial = Regex("""^(?:请|我)?(?:不(?:要|用|想|能|是|可以|必|(?=删|清|点|长按))|请勿|勿|(?:先|暂时)?别(?!的)|禁止)""")
        internal fun startsWithDenial(text: String) = denial.containsMatchIn(text)
        private val negativePrefix = Regex("(?:不要|不想|不用|不能|不可以|不必|不是|请勿|(?:^|请|先|暂时)(?:不|别))(?:再|帮我|给我|要)?$")
        /** 2026-11-05 用户删除“点一下”：不能经模糊兜底变成轻点或双击；听写内容不走此规则。 */
        internal fun isRetiredTapAlias(text: String): Boolean =
            collapseDoubled(text.filterNot { it.isWhitespace() }.trim('。', '，', '！', '？', '.', ',', '!', '?')) == "点一下"

        // 拼音模糊匹配：音节级编辑距离，最多容忍相差几个音节
        private const val PINYIN_FUZZY_MAX_DIST = 3

        /**
         * 连说两遍折叠（2026-09-22）：命令没触发时用户自然会说第二遍，VAD 未断句就被 ASR
         * 合成一句「X X」（如「经典经典」「上滑上滑」）——长度翻倍后 contains/拼音距离全失效
         * （「经典经典」vs「轻点」4:2 音节 dist 3 归一化 0.75 > 0.65 被拒，用户使用记录实锤）。
         * 同一 2~4 字片段精确重复两遍时折叠成单份再匹配，全部命令通用受益；
         * 听写内容不经命令匹配层，不受影响。
         */
        internal fun collapseDoubled(t: String): String {
            if (t.length % 2 != 0 || t.length < 4 || t.length > 8) return t
            val half = t.length / 2
            return if (t.substring(0, half) == t.substring(half)) t.substring(0, half) else t
        }

        // 拼音模糊匹配：归一化距离阈值（音节数越多越宽松）。
        // v0.55.3 0.5→0.65（半夜小声残缺触发不了，用户拍板牺牲误触换触发）；
        // v0.57.9 声母韵母拆分计分配套校准 0.65→0.55：拆分把差异计细分（原 1 分差可记 0.5），
        // 同阈值实际容差放宽 ~40%，闲话「个活动」0.625 钻进 0.65 门（单测拦截）——收回等量。
        // 校验：半夜残缺「死边号」新计分 0.375 仍兜住（比旧 0.67 被拒更好）；「经变」0.5 在内。
        // 回退条件：声母/韵母混淆样本又开始漏 → 0.55→0.6 微调
        private const val PINYIN_FUZZY_THRESHOLD = 0.55

        /**
         * 在 text 中寻找与 target 拼音最接近的字符窗口（v0.41.0 替换功能用）：
         * 先精确 indexOf；否则按 target 字数滑窗，取拼音编辑距离最小且达标的窗口——
         * 治「屏幕上是『不错』、用户照读却被听成『不措』」的听岔（拼音同即命中）。
         * 返回命中的字符区间（含头不含尾）；找不到返回 null。
         */
        fun findFuzzyRange(text: String, target: String): IntRange? {
            if (target.isEmpty()) return null
            val exact = text.indexOf(target)
            if (exact >= 0) return IntRange(exact, exact + target.length - 1)
            if (text.isEmpty()) return null
            val targetPy = syllables(pinyinOf(target))
            if (targetPy.isEmpty()) return null
            var best: IntRange? = null
            var bestDist = Double.MAX_VALUE
            for (start in 0..text.length - target.length) {
                val window = text.substring(start, start + target.length)
                val d = PinyinQuery(pinyinOf(window)).distance(targetPy)
                if (d >= 0 && d < bestDist) {
                    bestDist = d
                    best = IntRange(start, start + target.length - 1)
                    if (d == 0.0) break   // 同音即最优，无需继续滑
                }
            }
            return best
        }

        private fun syllables(pinyin: String) = pinyin.split(' ').filter { it.isNotEmpty() }.map(::splitInitial)

        private val retiredSounds by lazy { syllables(pinyinOf("点一下")) }

        private val INITIALS = listOf(
            "zh", "ch", "sh",  // 双字母声母先匹配，防 z/h 被拆
            "b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h", "j", "q", "x",
            "r", "z", "c", "s", "y", "w"
        )

        /** 拆单音节为 (声母, 韵母)；无合法声母（a/ai/an 等零声母音节）时声母为空串。
         *  internal（v0.57.10）：DictationTriggers 听写触发容差共用同一声韵口径，勿各写一套 */
        internal fun splitInitial(s: String): Pair<String, String> {
            for (ini in INITIALS) {
                if (s.startsWith(ini)) return ini to s.substring(ini.length)
            }
            return "" to s
        }

        /** 音节相似代价：全同 0 / 只差声母或只差韵母 0.5 / 全差 1（internal 供听写触发共用） */
        internal fun syllableCost(x: String, y: String): Double {
            if (x == y) return 0.0
            return syllableCost(splitInitial(x), splitInitial(y))
        }

        private fun syllableCost(x: Pair<String, String>, y: Pair<String, String>): Double = when {
            x == y -> 0.0
            x.first == y.first || x.second == y.second -> 0.5
            else -> 1.0
        }

        /**
         * 从 commands.json 的文本内容构建匹配器；解析失败返回空匹配器（匹配不到任何命令）。
         * customBindings = (自定义说法, 目标动作)：v0.39.0 用户语音绑定的外挂别名——
         * 复用目标命令的 id/action/group 生成条目并**前插**（匹配同分时自定义优先=用户显式意图）；
         * 目标动作不存在则跳过（UI 只列既有动作，正常不会发生）。
         */
        fun fromJson(
            json: String,
            customBindings: List<Pair<String, String>> = emptyList(),
        ): CommandMatcher {
            val entries = mutableListOf<Entry>()
            return try {
                val root = JSONObject(json)
                val groups = root.getJSONArray("groups")
                for (gi in 0 until groups.length()) {
                    val g = groups.getJSONObject(gi)
                    val gid = g.getString("id")
                    val cmds = g.getJSONArray("commands")
                    for (ci in 0 until cmds.length()) {
                        val c = cmds.getJSONObject(ci)
                        val id = c.getString("id")
                        val action = c.getString("action")
                        entries.add(Entry(id, action, gid, c.getString("command"), pinyinOf(c.getString("command"))))
                        val aliases = c.optJSONArray("aliases")
                        if (aliases != null) {
                            for (ai in 0 until aliases.length()) {
                                val w = aliases.getString(ai)
                                entries.add(Entry(id, action, gid, w, pinyinOf(w)))
                            }
                        }
                    }
                }
                val customs = mutableSetOf<String>()
                for ((phrase, action) in customBindings) {
                    val base = entries.firstOrNull { it.action == action }
                    if (base != null) {
                        entries.add(0, Entry(base.id, base.action, base.group, phrase, pinyinOf(phrase)))
                        customs.add(phrase)
                    } else if (action.startsWith("tap_number_") || action.startsWith("grid_tap_")) {
                        // 数字绑定（v0.50.0）：commands.json 无本体可搭车，自成条目前插（自定义优先）。
                        // action 合法性由 CustomBindings.isValidAction 在存储层把关，此处信任存储
                        entries.add(0, Entry("custom_$action", action, "custom", phrase, pinyinOf(phrase)))
                        customs.add(phrase)
                    }
                    // 动作既不存在也非数字 → 跳过（UI 只列可绑动作，正常不会发生）
                }
                CommandMatcher(entries, customs)
            } catch (e: Exception) {
                CommandMatcher(emptyList())
            }
        }
    }
}

package com.voicecontrol.app

import kotlin.math.floor
import kotlin.math.roundToInt

/** 数字确定目标，不代表要增减多少。一次语音只计算一次操作。 */
internal object SliderControl {
    enum class Result(val message: String) {
        SENT(""), HIDDEN("请先说「显示编号」"), MISSING("未找到对应编号"),
        CHANGED("编号已变化\n请使用当前编号"), NOT_SLIDER("该编号对应的控件不是滑块"),
        UNSUPPORTED("当前滑块不支持语音调节"), LIMIT("滑块已达调节边界"),
        VOLUME_LIMIT(FeedbackText.VOLUME_PROTECTION), COOLDOWN("请稍后再调节"),
        FAILED("滑块未响应"), DISCONNECTED("无障碍服务未连接");
        val sent get() = this == SENT
        fun feedback(increase: Boolean) = when {
            this != LIMIT -> message
            increase -> "滑块已达上限"
            else -> "滑块已达下限"
        }
    }

    fun sameTarget(heard: NumberReviewContext.Snapshot, visible: NumberReviewContext.Snapshot,
                   index: Int, liveKey: String): Boolean {
        if (heard.windowId != visible.windowId || heard.packageName != visible.packageName) return false
        return heard.targets.getOrNull(index) == liveKey && visible.targets.getOrNull(index) == liveKey
    }

    // 只忽略滑块当前的百分数。名称、窗口、节点和位置仍必须相同。
    private val percentage = Regex("""[0-9]+(?:[.,][0-9]+)?\s*[%％]""")
    fun stableLabel(value: CharSequence?) = value?.toString()?.let { percentage.replace(it, "%") }

    /** 只记这一根滑块，不把整个页面的可见文字留给重复任务。 */
    class Replay private constructor(
        val plan: CommandRouting.Decision.AdjustSlider,
        private val window: Int, private val owner: String, private val target: String, private val page: Any
    ) {
        companion object {
            fun remember(plan: CommandRouting.Decision.AdjustSlider, snapshot: NumberReviewContext.Snapshot?,
                         page: Any?): Replay? {
                if (snapshot == null || page == null || plan.number !in snapshot.sliderNumbers) return null
                val key = snapshot.targets.getOrNull(plan.number - 1) ?: return null
                return Replay(plan, snapshot.windowId, snapshot.packageName, key, page)
            }
        }

        fun current(snapshot: NumberReviewContext.Snapshot?, pageNow: Any?) = snapshot?.takeIf {
            page === pageNow && it.windowId == window && it.packageName == owner &&
                plan.number in it.sliderNumbers && it.targets.getOrNull(plan.number - 1) == target
        }
    }

    private val forward = setOf("增加", "调高", "调大", "增大", "提高")
    private val verbs = forward + setOf("降低", "减少", "调低", "调小", "减小")
    private val verb = verbs.joinToString("|", prefix = "(", postfix = ")")
    private const val digit = "[0-9零一二两三四五六七八九十百]"
    private val digits = "($digit{1,4})"
    private val target = "(?:编号|第|滑块)?"+digits+"(?:号|(?:号|个)?(?:滑块|滑条))?"
    private val verbFirst = Regex(verb + target)
    private val targetFirst = Regex(target + verb)
    // 2026-12-21：「降第六」中的「第六」会被宽松编号提取抢走。先听完整动词，数字绝不猜。
    private val bySound by lazy { verbs.associateBy(::pinyinOf) }
    private val spokenVerb = Regex("""^(?:请勿|别|不(?:要|想|用)?)?([一-鿿]{2})(?=(?:编号|第|滑块)?$digit)|(?<=$digit|[号块条])([一-鿿]{2})$""")

    private fun canonical(text: String): String? {
        if (text.length !in 3..20) return null
        val match = spokenVerb.find(text) ?: return null
        val token = match.groups[1] ?: match.groups[2] ?: return null
        val name = bySound[pinyinOf(token.value)] ?: return null
        return text.replaceRange(token.range, name)
    }

    /** 只判断读音。执行前必须由路由核对可见滑块编号。 */
    fun spoken(text: String) = parse(text) ?: canonical(text)?.let(::parse)

    fun plan(text: String, context: CommandRouting.UtteranceContext): CommandRouting.Decision? {
        parse(text)?.let { return it }
        val restored = canonical(text)
        if (restored != null) {
            val adjustment = parse(restored)
            if (adjustment != null && context.labelsVisible && !context.gridShowing &&
                adjustment.number in context.sliderNumbers) return adjustment
            return CommandRouting.Decision.IgnoreAdjustment
        }
        return if (resemblesAdjustment(text)) CommandRouting.Decision.IgnoreAdjustment else null
    }
    // 「调第七」不能从中抠出「第七」当点击，带数量单位或否定的句子也不执行。
    private val incomplete = Regex("""^(?:请勿|别|不(?:要|想|用)?)?(?:(?:调第|$verb)(?:第|编号|滑块)?$digits|$target$verb)""")
    fun resemblesAdjustment(text: String): Boolean = incomplete.containsMatchIn(text)
    private val count = Regex("""[1-9][0-9]{0,3}|[一二两三四五六七八九][零一二两三四五六七八九]?|[一二三四五六七八九]?十[一二三四五六七八九]?""")

    fun parse(text: String): CommandRouting.Decision.AdjustSlider? {
        if (text.length !in 3..18) return null
        val first = verbFirst.matchEntire(text)
        val m = first ?: targetFirst.matchEntire(text) ?: return null
        val action = m.groupValues[if (first == null) 2 else 1]
        val raw = m.groupValues[if (first == null) 1 else 2]
        val n = if (count.matches(raw)) raw.toIntOrNull() ?: DigitParser.parseChineseNumber(raw) else null
        return CommandRouting.Decision.AdjustSlider(n ?: 0, action in forward)
    }

    fun repeatDelay(now: Long, nextAllowed: Long, circuitDelay: Long) = maxOf(0L, nextAllowed - now, circuitDelay)

    data class Range(val min: Float, val max: Float, val current: Float, val integer: Boolean)
    sealed class Step {
        data class Set(val target: Float) : Step()
        data object Native : Step()
        data object Unsupported : Step()
        data object Limit : Step()
        data object VolumeLimit : Step()
    }

    // 已知亮度条按自身全程调节。控制中心两根无名条可能用同一 id，不能凭左右位置绕过音量上限。
    fun namedVolume(description: String) =
        "音量" in description || description.contains("volume", ignoreCase = true) || "声音" in description

    fun mayControlVolume(system: Boolean, description: String): Boolean {
        val name = description.lowercase()
        if (namedVolume(name)) return true
        return system && "亮度" !in name && "brightness" !in name
    }

    fun step(range: Range?, increase: Boolean, canSet: Boolean, canStep: Boolean,
             capVolume: Boolean, mediaLevels: Int = 0, namedVolume: Boolean = false): Step {
        val native = if (canStep && !(increase && capVolume)) Step.Native else Step.Unsupported
        if (range == null) return native
        val (min, max, now, integer) = range
        val span = max - min
        if (!span.isFinite() || span <= 0 || now !in min..max) return Step.Unsupported
        if (increase && now >= max || !increase && now <= min) return Step.Limit
        if (!canSet) return native
        val limit = VoiceControlService.VOLUME_CAP_PERCENT / 100f
        val fraction = if (mediaLevels > 0) floor(mediaLevels * limit) / mediaLevels else limit
        val cap = if (capVolume && increase) {
            val top = min + span * minOf(limit, fraction)
            if (integer) floor(top) else top
        } else max
        if (now >= cap && increase) return Step.VolumeLimit
        // 小范围整数每次一格，连续滑块 2%。已知媒体音量刻度按系统的一格。
        val mediaScale = capVolume && mediaLevels > 0 &&
            (namedVolume || integer && min == 0f && span == mediaLevels * 100f)
        val delta = if (mediaScale) span / mediaLevels else span * .02f
        val amount = if (integer) delta.roundToInt().coerceAtLeast(1).toFloat() else delta
        val target = (if (increase) now + amount else now - amount).coerceIn(min, cap)
        return if (target == now) Step.Limit else Step.Set(target)
    }
}

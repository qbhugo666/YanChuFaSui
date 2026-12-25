package com.voicecontrol.app

import com.voicecontrol.app.CommandRouting.Decision

/** 只在当前页的编号里辨认动作。动词可同音，号码本身必须读全，不能拿「人」猜 2。 */
internal object SpokenNumber {
    private const val NUMBER = "(?:[1-9][0-9]?|[一二两三四五六七八九]|[二三四五六七八九]?十[一二三四五六七八九]?)"
    private val whole = Regex("([一-鿿]{2})第?($NUMBER)(?:个|号)?")
    private val bare = Regex("[零一二两三四五六七八九]{2}")
    private val fragment = Regex("([一-鿿]{0,2}?)($NUMBER)")
    private val pointOrdinal = Regex("([一-鿿]{2})($NUMBER)(?:个|号)?")
    private val endings = setOf("an", "wan", "ji", "qi")
    private val measured = Regex("(?:点击|长按|按住)$NUMBER(?:次|秒|分钟|遍)")
    private val ordinalOrClock = Regex("(?:第$NUMBER(?:次|遍)|点${NUMBER}分)")
    fun isOrdinalOrClock(text: String) = ordinalOrClock.matches(text)
    // 「第二个」可以选编号，「第二个问题」里的序号不是点击目标。
    private val ordinal = Regex("第\\s*$NUMBER\\s*(?:个|格子?|号)")

    fun embeddedOrdinal(text: String): Boolean {
        if ('第' !in text) return false
        val phrase = text.trim().trimEnd('，', '。', '！', ',', '.', '!')
        val span = ordinal.find(phrase)?.range ?: return false
        // 只排除带后文或陈述性的序号。动词本身可能是「点积」等近音，留给原有编号判断。
        return span.last != phrase.lastIndex || phrase.take(span.first).trimEnd().endsWith("是")
    }
    // 「不要 / 不是」丢掉首音后，常只剩孤立的「要 / 是 / 试」。不从这类残句截出动作。
    private val denial = Regex("(?:.*(?:不可以|不[叫要用想能是]?|别|勿)|[要是试])(?:再|给我|帮我)?(.+)")
    private val deniedAction = Regex("(.{1,2}?)第?($NUMBER)(?:个|号)?")
    private val decimal = Regex("[0-9零一二两三四五六七八九十百]+点[0-9零一二三四五六七八九]+")
    private val prefixed = Regex("(.+)(?:点击|长按|按住)第?$NUMBER(?:个|号)?")
    private val tapLead = Regex("(?:请|请你|帮我|给我|麻烦|再|直接|现在|先|去|我想|我要|轻|单|双|点)+")

    // 「别点二」有时只剩「节点二」。单字「点」嵌在名词或钟点里时，不能截取后半句去点。
    fun embeddedTap(text: String): Boolean {
        val at = text.lastIndexOf('点')
        if (at <= 0 || text.startsWith("点击", at)) return false
        val lead = text.substring(0, at)
        return !tapLead.matches(lead) && !(lead.length == 2 && pinyinOf(lead) == "dian ji")
    }

    data class Target(val number: Int, val hold: Boolean, val literal: Boolean)

    // 「点第四」被写成「电梯四」。只辨认完整的动词和号码，不能截取「电梯四楼」。
    // 不加到通用数字、网格、听写或全局词表中。
    internal fun ordinalTap(text: String): Target? {
        val (verb, digits) = pointOrdinal.matchEntire(text)?.destructured ?: return null
        if (pinyinOf(verb) != "dian ti") return null
        return Target(DigitParser.parseBareNumber(digits) ?: return null, false, false)
    }

    // 「点七声」中的七很可能是“击”。最后一音没说清，不能截出中间的 7。
    fun uncertainTap(text: String): Boolean {
        if (text.length != 3 || text.last() !in '一'..'鿿' || text.last() in "个号格下次遍秒") return false
        if (DigitParser.normalizeDigitHomophones(text.takeLast(1)).first() in "零一二两三四五六七八九十") return false
        return pinyinOf(text.take(2)) in uncertainVerbs
    }

    private val uncertainVerbs = setOf("dian qi", "dian ti", "dian ji")

    fun needsDigitCheck(text: String): Boolean {
        if (text.length != 4 || !text.startsWith("点击") || text[2] !in "一二三四五六七八九" ||
            text.last() !in DigitParser.digitHomophones) return false
        return bare.matches(DigitParser.normalizeDigitHomophones(text.drop(2)))
    }

    fun parse(text: String): Target? {
        val (verb, digits) = whole.matchEntire(text)?.destructured ?: return null
        val literal = verb == "点击" || verb == "长按" || verb == "按住"
        val hold = if (literal) verb != "点击" else when {
            soundsLikeHold(verb) -> true
            pinyinOf(verb) == "dian ji" -> false
            else -> return null
        }
        return Target(DigitParser.parseBareNumber(digits) ?: return null, hold, literal)
    }

    // 「长」在这个动词里读 cháng。不要改变拼音库对其他多音字或听写内容的处理。
    fun soundsLikeHold(word: String): Boolean = word.length == 2 &&
        (word.first() == '长' || pinyinOf(word.take(1)) == "chang") && pinyinOf(word.takeLast(1)) == "an"

    fun isNegated(text: String): Boolean {
        // 「勿 / 误点击」可能只剩前面的 wu 音，不能截取后半句执行。
        val prefix = prefixed.matchEntire(text)?.groupValues?.get(1)
        if (prefix != null && prefix.last() !in "五5" && pinyinOf(prefix.takeLast(1)) == "wu") return true
        if (text.none { it in "不别勿" } && (text.isEmpty() || text.first() !in "要是试")) return false
        // 先取出否定词后的部分，否则「不是」「勿」会被数字纠音改成「不十」「五」。
        val action = denial.matchEntire(text)?.groupValues?.get(1) ?: return false
        val (verb, digits) = (deniedAction.matchEntire(action)
            ?: deniedAction.matchEntire(DigitParser.normalizeDigitHomophones(action)))?.destructured ?: return false
        return verb.startsWith("点") || verb == "第" || parse(verb + digits) != null
    }

    /** 主路可能漏掉了开头。只用完整数字核对，不能从「十二」截一个「二」。 */
    fun trailingNumber(text: String): Int? {
        if (bare.matches(text)) return DigitParser.parseBareNumber(text)
        // 「点击十二」只听见「第二」也要核对。两遍号码不一致时不点，不把 12 改成 2。
        if (text.startsWith("第")) return DigitParser.parseBareNumber(text.drop(1).removeSuffix("个"))
        val (prefix, digits) = fragment.matchEntire(text)?.destructured ?: return null
        if (prefix.isNotEmpty() && (prefix.any { it in "零一二两三四五六七八九十百不别勿" } ||
                pinyinOf(prefix.takeLast(1)) !in endings)) return null
        return DigitParser.parseBareNumber(digits)
    }

    /** 「七」和「长按期」相互佐证。没有主路的数字作证，绝不把「长安寺」当成长按 4。 */
    fun confirmedHold(text: String, number: Int): Boolean {
        if (text.length != 3 || !(text.startsWith("长按") || text.startsWith("按住"))) return false
        val digit = DigitParser.digitHomophones[text.last()] ?: return false
        return DigitParser.parseChineseNumber(digit.toString()) == number
    }

    fun plan(text: String, ctx: CommandRouting.UtteranceContext): Decision? {
        if (isNegated(text) || measured.matches(text) || decimal.matches(text) || isOrdinalOrClock(text))
            return Decision.IgnoreNumber
        if (!ctx.labelsVisible || ctx.gridShowing) return null
        // 「是」既可能是按钮原字，也常被误转成四或十。只查同名文字，不按十号。
        if (text == "点击是" || text == "点是") return Decision.TapText("是")
        // 动词也只靠同音时，不能替用户点「是」或把它当成 10。
        if (text.length == 3 && text.last() == '是' && pinyinOf(text.take(2)) == "dian ji")
            return Decision.IgnoreNumber
        if (uncertainTap(text) && text.startsWith("点七")) return Decision.IgnoreNumber
        val target = parse(text) ?: ordinalTap(text) ?: return null
        if (target.literal) return null
        if (target.number !in 1..(ctx.visibleLabelCount ?: 0) || target.number in ctx.sliderNumbers)
            return Decision.IgnoreNumber
        return if (target.hold) Decision.LongPressNumber(target.number, restored = true)
        else Decision.TapNumber(target.number, restored = true)
    }
}

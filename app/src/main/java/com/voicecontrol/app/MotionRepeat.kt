package com.voicecontrol.app

/** 只约束轻声补听新增的重复入口。主路明确说出的重复仍可按原规则回放。 */
internal class MotionRepeat private constructor(
    private val action: String,
    private val page: Any,
    private val time: Long,
) {
    fun valid(now: Long, currentPage: Any?) = page === currentPage && now - time in 0L..15_000L

    fun canDispatch(now: Long, currentPage: Any?, current: MotionRepeat?, lastAction: String?,
                    repeating: Boolean, latest: Boolean) =
        current === this && lastAction == action && !repeating && latest && valid(now, currentPage)

    companion object {
        private val motions = setOf("swipe_up", "swipe_down", "swipe_left", "swipe_right",
            "nudge_up", "nudge_down", "nudge_left", "nudge_right")
        private val whole = Regex("(?:重复|再来)(10|[1-9一二两三四五六七八九十])(?:次|遍)")
        private val fragment = Regex("(?:复|付|富|夫)?([1-9一二两三四五六七八九十其])(?:次|遍|词|此|茨)")
        fun after(action: String, now: Long, page: Any?): MotionRepeat? =
            if (page != null && action in motions) MotionRepeat(action, page, now) else null

        fun complete(text: String) = whole.matches(text)

        // 数字和量词完整，动词的开头可能被切掉或只剩韵母。这里只申请用原声复核。
        // 全句若含否定词，不扩展到「不会一次」「不要一次」这类日常表达。
        fun unclearVerb(text: String): Boolean {
            if (text.length !in 3..4 || text.last() !in "次遍" ||
                text[text.length - 2] !in "123456789一二两三四五六七八九十") return false
            if (text.length == 3) return text.first() == '不'
            if (complete(text) || CommandMatcher.startsWithDenial(text)) return false
            return pinyinOf(text.take(2)).endsWith("ong fu")
        }

        // 用户实录中「重复三次」的中间音会变成 shen / sheng / xuan 等。
        // 这里只决定能否复听，不把这个音当作次数。只接受刚才的滑动，不复点或删字。
        fun unclearCount(text: String): Boolean {
            if (text.length != 4 || !text.startsWith("重复") || text.last() !in "次遍" ||
                text[2] in "上下几多每" || complete(text)) return false
            return pinyinOf(text[2].toString()) in unclearNasal
        }

        private val unclearNasal = setOf("shen", "sheng", "shan", "suan", "xuan")

        // 整个动词或中间的鼻音被黏在一起时，对同一次录音尝试另一种读速。
        // 不改原录音和主识别，也不从「上次」推断次数。
        fun recheck(text: String): SpeechReview.Onset? {
            if (text.length != 4 || text.last() !in "次遍" || CommandMatcher.startsWithDenial(text)) return null
            if (text.startsWith("不会") && text.endsWith("一次")) return SpeechReview.Onset.REPEAT_FAST
            val count = pinyinOf(text[2].toString())
            if (count != "shang" && count !in unclearNasal) return null
            val verb = pinyinOf(text.take(2))
            return if (verb.endsWith("ong fu") || verb.endsWith("eng fu")) SpeechReview.Onset.REPEAT_SLOW else null
        }

        // 残句只能申请核对同一段声音。没有重新听清动词、次数和量词，绝不凭文字发起重复。
        fun candidate(first: String): Int? {
            if (first.isEmpty()) return 0
            if (first.length in 2..3 && first.endsWith("以前") && first.first() !in "别勿") return 1
            val digit = fragment.matchEntire(first)?.groupValues?.get(1) ?: return null
            return DigitParser.parseBareNumber(DigitParser.normalizeDigitHomophones(digit))
        }

        fun agrees(count: Int, second: String): Boolean {
            val digits = whole.matchEntire(second)?.groupValues?.get(1) ?: return false
            return count == 0 || DigitParser.parseBareNumber(digits) == count
        }
    }
}

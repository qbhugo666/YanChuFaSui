package com.voicecontrol.app

/** 每次只保留最新一次反馈。文字和声波占同一个位置，提醒级别与文字内容相互独立。 */
internal class CapsuleFeedback {
    enum class Tone { BLUE, AMBER, RED }
    data class Frame(val text: String?, val tone: Tone, val holdMs: Long, val maxLines: Int = 1) {
        val showWave get() = text == null
    }

    private val lineBreaks = Regex("[\\p{Cc}\\p{Zl}\\p{Zp}]+")
    private var until = 0L
    private var warningUntil = 0L

    fun reset() {
        until = 0L
        warningUntil = 0L
    }

    fun assistantMessage(message: String, question: Boolean, now: Long): Frame? {
        if (now < warningUntil) return null
        val text = FeedbackText.plain(message.replace(lineBreaks, " "))
        if (text.isEmpty()) return null
        until = 0L
        val holdMs = if (question) 15_000L else (1_000L + 200L * text.length).coerceIn(5_000L, 14_000L)
        return Frame(text, Tone.BLUE, holdMs, maxLines = if (text.length <= 16) 2 else 10)
    }

    /** null 专指回到声波。未确认的原始转写不能覆盖执行结果。 */
    fun present(message: String?, persistent: Boolean, now: Long, tone: Tone = Tone.BLUE): Frame? {
        val text = message?.let(FeedbackText::plain)
        if (text == null) {
            if (now < until) return null
            reset()
            return Frame(null, Tone.BLUE, 0L)
        }
        if (text.isEmpty() || text.startsWith("识别：")) return null
        val holdMs = when {
            persistent || tone == Tone.RED -> 0L
            '\n' in text -> 3000L
            text.length > 8 -> 2500L
            tone == Tone.AMBER || text.length > 6 -> 2200L
            else -> 1500L
        }
        until = now + holdMs
        warningUntil = when {
            tone == Tone.BLUE -> 0L
            holdMs == 0L -> Long.MAX_VALUE
            else -> until
        }
        return Frame(text, tone, holdMs, maxLines = if (tone == Tone.BLUE && text.length <= 4) 1 else 4)
    }
}

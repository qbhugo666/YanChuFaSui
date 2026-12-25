package com.voicecontrol.app

/** 保留「推除」「走出」等近音逃生口令。精确的「退出」不经过这里。 */
internal class ExitAttempts {
    private val times = ArrayDeque<Long>()
    fun clear() = times.clear()

    fun record(action: String, text: String, now: Long): Int {
        if (action != "exit_session" || CommandMatcher.startsWithDenial(text)) return 0
        val syllables = pinyinOf(text).split(' ')
        if ("tui" !in syllables && syllables.lastOrNull() != "chu") return 0
        while (times.isNotEmpty() && now - times.first() !in 0L..30_000L) times.removeFirst()
        times.addLast(now)
        return times.size.also { if (it == 3) clear() }
    }
}

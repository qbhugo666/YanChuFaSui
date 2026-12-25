package com.voicecontrol.app

/** 确认点按会话开始后经过的分钟计。最后的截止时间独立于确认点。 */
internal class SessionTiming(
    val startedAtMs: Long,
    confirmationMinutes: List<Int>,
) {
    private val minutes = confirmationMinutes.toList()
    @Volatile
    var confirmedCount = 0
        private set

    val hardDeadlineMs = startedAtMs + MAX_MINUTES * MINUTE_MS
    val totalConfirmations: Int get() = minutes.size
    val confirmationsRemaining: Int get() = totalConfirmations - confirmedCount
    val deadlineMs: Long get() = minutes.getOrNull(confirmedCount)?.let { startedAtMs + it * MINUTE_MS }
        ?: hardDeadlineMs
    val reminderMs: Long get() = deadlineMs - REMINDER_MS

    init { require(valid(minutes)) }

    fun expired(now: Long): Boolean = now >= deadlineMs
    fun inReminderWindow(now: Long): Boolean = now in reminderMs until deadlineMs
    fun canResetAt(now: Long, testBuild: Boolean): Boolean =
        testBuild && confirmationsRemaining == 0 && inReminderWindow(now)

    fun reminder(testBuild: Boolean): String = when {
        confirmationsRemaining > 0 -> "请说「继续」"
        testBuild -> "聆听即将结束\n说「重置」可重新计时"
        else -> "聆听即将结束"
    }

    /** 2026-12-23 用户指定，仅调试版允许显式开始新一轮。原计时器不可延期。
     * 识别和交付都必须落在同一轮的最终提醒内，队列里迟到的话不能重开麦克风。 */
    fun nextRound(phrase: String, heardAt: Long?, now: Long, testBuild: Boolean,
                  heardMode: String?, currentMode: String): SessionTiming? {
        if (heardAt == null || heardAt > now || !canResetAt(heardAt, testBuild) || !inReminderWindow(now) ||
            heardMode != "ordinary" || currentMode != "ordinary" ||
            phrase.trim().trimEnd('。', '！', '!', '.', '，', ',') != "重置") return null
        return SessionTiming(now, minutes)
    }

    enum class Continuation { ADVANCED, EARLY, FINAL, EXPIRED }

    fun continueAt(now: Long): Continuation {
        if (expired(now)) return Continuation.EXPIRED
        if (confirmationsRemaining == 0) return Continuation.FINAL
        if (!inReminderWindow(now)) return Continuation.EARLY
        confirmedCount++
        return Continuation.ADVANCED
    }

    companion object {
        const val MAX_MINUTES = 25
        const val MINUTE_MS = 60_000L
        const val REMINDER_SECONDS = 20
        private const val REMINDER_MS = REMINDER_SECONDS * 1_000L
        const val PREF_CONFIRMATIONS = "session_confirm_minutes"
        const val PREF_REMINDER_SEEN = "session_duration_reminder_seen"
        val DEFAULT_CONFIRMATIONS = listOf(5, 10, 15, 20)

        private fun valid(points: List<Int>): Boolean =
            points.all { it in 1 until MAX_MINUTES } && points.zipWithNext().all { (a, b) -> a < b }

        fun decode(value: String?): List<Int> {
            if (value == "") return emptyList()
            if (value == null || value.length > (MAX_MINUTES - 1) * 3) return DEFAULT_CONFIRMATIONS
            val points = value.split(',').map { it.toIntOrNull() ?: return DEFAULT_CONFIRMATIONS }
            return if (valid(points)) points else DEFAULT_CONFIRMATIONS
        }

        fun segmentMinutes(points: List<Int>): List<Int> =
            (listOf(0) + points + MAX_MINUTES).zipWithNext { start, end -> end - start }
    }
}

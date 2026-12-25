package com.voicecontrol.app

/** 主检测没有切出一句时保留两次解码的证据。这里不派发动作，也不拼接两次转写。 */
internal class QuietCommand private constructor(
    val phrase: String,
    val original: String,
    private val other: String,
    private val action: String,
) {
    fun stillValid(matcher: CommandMatcher, noConflict: (String) -> Boolean): Boolean =
        confirm(original, other, matcher)?.let { it.action == action && it.phrase == phrase } == true &&
            (original == phrase || noConflict(original))

    companion object {
        // 主路漏掉整句时只接纳完整的内置动作。锁屏、发消息、点某个数字不靠残音推断。
        private val navigation = setOf(
            "swipe_up", "swipe_down", "swipe_left", "swipe_right", "go_back", "go_home", "open_recents",
            "nudge_up", "nudge_down", "nudge_left", "nudge_right", "show_labels", "show_grid",
            "hide_overlays", "show_notifications", "show_quick_settings", "pause_media"
        )
        private val edits = setOf("text_delete", "text_clear")
        private val confirmed = setOf("tap", "double_tap", "long_press", "text_cursor_left", "text_cursor_right",
            "volume_up", "volume_down")
        private val names = setOf("下一个", "下一条")

        internal fun confirm(initial: String, full: String, matcher: CommandMatcher): QuietCommand? {
            if (full.length !in 2..7 || initial.length > 7 ||
                listOf(initial, full).any { text ->
                    text.any { it in "别勿不没否" } || text.contains("退出") || text.contains("继续") ||
                        matcher.matchStrict(text)?.let(matcher::isCustomMatch) == true
                }) return null
            val heard = initial.ifEmpty { full }
            if (full in names && (initial == full || initial == "再" + full.drop(1)) &&
                matcher.matchStrict(full) == null && matcher.matchStrict(initial) == null)
                return QuietCommand(full, initial, full, "tap_text")
            val match = matcher.literal(full) ?: return null
            val same = initial == full
            val allowed = when (match.action) {
                in edits, in confirmed -> same
                in navigation -> same || initial.isBlank() ||
                    (full.endsWith(initial) && initial.length >= 2 && matcher.matchStrict(initial) == null)
                else -> false
            }
            return if (allowed) QuietCommand(full, heard, full, match.action) else null
        }

        /**
         * 2026-12-24 原声回放发现，日常与轻声检测之间有一批整句无人处理。
         * 复用已有停顿，最多两次实际解码。有编辑意图时再从另一种频谱核对整句，
         * 两次均听到原字才交给原有的焦点、密码和页面检查。
         */
        fun recover(clip: SoftSpeech.Clip, previous: String?, matcher: CommandMatcher,
                    decode: (FloatArray, Int) -> String?): QuietCommand? {
            val whole = clip.fullCheck() ?: return null
            if (!previous.isNullOrBlank() && (CommandMatcher.startsWithDenial(previous) ||
                    previous.length > 7 || previous.any { it in "不没别勿" })) return null
            fun checkConsonants() = SpeechWindow.articulate(whole, .92f, 1.08f)
            val check = if (previous != null && (matcher.literal(previous)?.action in edits || previous in names))
                checkConsonants() else whole
            val again = decode(check, 0)?.replace(" ", "") ?: return null
            if (previous != null) return confirm(previous, again, matcher)
            confirm("", again, matcher)?.let { return it }
            // 整句第一次通过人声检测时也能核对一次编辑/点按。两次必须是同一口令。
            if (again.isEmpty() || confirm(again, again, matcher) == null) return null
            val checked = decode(checkConsonants(), 0)?.replace(" ", "") ?: return null
            return if (checked == again) confirm(again, checked, matcher) else null
        }
    }
}

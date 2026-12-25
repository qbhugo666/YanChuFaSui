package com.voicecontrol.app

/** 胶囊和使用记录共用动作名与提示。原始识别文本、用户输入和匹配逻辑独立。 */
internal object FeedbackText {
    const val NO_REPEAT = "没有可重复的动作"
    const val VOLUME_PROTECTION = "已达 ${VoiceControlService.VOLUME_CAP_PERCENT}% 音量保护上限"
    const val SOURCE_NOT_FOUND = "未找到原文"
    const val SELECT_EDITOR = "请先选中输入框"
    const val EDITOR_CHANGED = "输入框已变化"
    const val SMALLEST_CELL = "已到最小格\n请说「轻点」或「退回」"
    const val GRID_EXAMPLE = "细分请说「第二格」\n点击请说「点击二」"
    const val RECORDING_FULL = "录制步数已达上限\n请说「完成」"

    private val symbols = Regex(
        """[0-9#*]\uFE0F?\u20E3|[\x{1F000}-\x{1FAFF}\u2600-\u27BF\u231A-\u231B\u23E9-\u23F3\u23F8-\u23FA\uFE0F]"""
    )
    // 只识别旧记录尾部的状态标记。不能删掉标题、口令或听写内容中的「已执行」。
    private val oldSuccess = Regex("""(?:\s*\u2705(?:\s*已执行)?| · 已执行)(?=(?:（[^（）]*）)?$)""")
    private val oldSent = Regex("""(?:\s*\u2705\s*| · )已派发(?=(?:（[^（）]*）)?$)""")
    private val oldRepeat = Regex("""^重复 (\d+) 次 · (已开始|已全部派发)$""")
    private val spaces = Regex("""[ \t]{2,}""")

    fun plain(value: String): String {
        if (!symbols.containsMatchIn(value)) return value.trim()
        return value.replace(symbols, "").replace("\u200D", "").replace(spaces, " ").trim()
    }

    fun result(value: String): String {
        val text = value.removePrefix("→ ").trim()
        if (text.isEmpty()) return "未触发操作"
        val status = text.replace(oldSent, "（已派发）").replace(oldSuccess, "")
        val label = plain(status).replace("「」", "「表情」").ifEmpty { "未触发操作" }
        return when (label) {
            "还没有可重复的动作", "无法重复" -> NO_REPEAT
            "没找到原文" -> SOURCE_NOT_FOUND
            "已达音量上限", "已达音量上限 ${VoiceControlService.VOLUME_CAP_PERCENT}%" -> VOLUME_PROTECTION
            else -> oldRepeat.replace(label, "重复 $1 次（$2）")
        }
    }

    /** 说法可以不同，显示名称只取决于动作。数字、网格、文字目标由各自的执行结果提供。 */
    fun command(action: String): String = when (action) {
        "go_home" -> "回到桌面"
        "open_recents" -> "最近任务"
        "exit_session" -> "退出"
        "hide_grid" -> "隐藏网格"
        else -> CustomBindings.ACTION_LABELS[action] ?: "操作完成"
    }

    /** 成功只记动作。失败必须明示，避免省掉成功标记后无法分辨结果。 */
    fun outcome(label: String, success: Boolean, detail: String = "") =
        if (success) "→ $label$detail" else "→ $label（未执行）$detail"

    fun gridZoom(cell: Int, count: Int, showing: Boolean, atMinimum: Boolean, zoomed: Boolean) = when {
        !showing -> "请先说「显示网格」"
        atMinimum -> SMALLEST_CELL
        zoomed -> "第 $cell 格"
        count > 0 && cell !in 1..count -> "当前网格仅有 $count 格"
        else -> "网格细分失败"
    }

    fun target(name: String, hold: Boolean = false): String {
        val label = plain(name)
        val verb = if (hold) "长按" else "点击"
        return when {
            label.length in 1..2 -> verb + label
            !hold && label.length in 3..4 -> label
            else -> "已$verb"
        }
    }
}

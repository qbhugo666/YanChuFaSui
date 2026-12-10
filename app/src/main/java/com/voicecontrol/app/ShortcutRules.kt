package com.voicecontrol.app

/** Compare the saved suffix literally. The recognizer's transcript is never rewritten. */
internal object ShortcutWords {
    private val prefixes = listOf("执行", "直行", "只行", "之行", "执型")
    private val reserved = setOf("退出", "继续", "输入", "听写", "停止快捷操作", "拖动起点", "拖动终点")
    fun ordinary(heardMode: String?, currentMode: String) =
        (heardMode == null || heardMode == "ordinary") && currentMode == "ordinary"

    fun <T> resolve(text: String, ordinary: Boolean, saved: (String) -> T?): T? {
        if (!ordinary) return null
        val prefix = prefixes.firstOrNull(text::startsWith) ?: return null
        val name = text.substring(prefix.length)
        return if (VoiceShortcut.validName(name)) saved(name) else null
    }

    fun nameError(name: String, old: String?, exists: (String) -> Boolean, commands: Set<String>): String? = when {
        !VoiceShortcut.validName(name) -> "请用 1 到 24 个文字或数字，并避开「退出」"
        name == old -> null
        exists(name) -> "已有同名快捷操作，请换个口令"
        name in reserved || name in prefixes || RecorderControl.parse(name) != null ||
            name in commands || prefixes.any { it + name in commands } -> "这个说法已是操作口令，请换个名字"
        else -> null
    }
}

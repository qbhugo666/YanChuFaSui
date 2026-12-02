package com.voicecontrol.app

/**
 * 2026-11-04：用户指定操作后 1.5 秒补读编号，独立于页面通知和位置是否变化。
 * 仅保留最后一次已派发操作的任务；不执行动作、不轮询。refresh 必须由主线程队列执行。
 */
internal class ActionLabelRefresh(
    private val postDelayed: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val isVisible: () -> Boolean,
    private val refresh: () -> Unit,
) {
    enum class CommandEffect { NAVIGATION, GESTURE, INPUT, STOP, NONE }

    companion object {
        // 每个生产命令必须明确归类；测试直接对照 commands.json，新增命令不能悄悄漏接。
        val commandEffects: Map<String, CommandEffect> = buildMap {
            listOf("go_back", "go_home", "open_recents", "show_notifications",
                "show_quick_settings", "take_screenshot").forEach { put(it, CommandEffect.NAVIGATION) }
            listOf("swipe_up", "swipe_down", "swipe_left", "swipe_right", "nudge_up",
                "nudge_down", "nudge_left", "nudge_right", "zoom_in", "zoom_out",
                "tap", "double_tap", "long_press").forEach { put(it, CommandEffect.GESTURE) }
            listOf("text_cursor_left", "text_cursor_right", "text_delete", "text_clear")
                .forEach { put(it, CommandEffect.INPUT) }
            listOf("exit_session", "lock_screen", "hide_labels", "hide_overlays", "show_grid")
                .forEach { put(it, CommandEffect.STOP) }
            listOf("volume_up", "volume_down", "volume_mute", "play_media", "pause_media",
                "show_labels", "hide_grid", "grid_back").forEach { put(it, CommandEffect.NONE) }
        }
    }

    /** 2026-11-05：导航走系统动作，不经过手势入口；输入取消上一次遗留的补读。 */
    fun runCommand(action: String, execute: () -> Boolean): Boolean {
        val effect = commandEffects[action]
        if (effect == CommandEffect.INPUT || effect == CommandEffect.STOP) cancel()
        val dispatched = execute()
        if (effect == CommandEffect.NAVIGATION) onDispatched(dispatched)
        // 手势由底层派发结果触发，避免 tap 分支的历史 true 返回造成假触发。
        return dispatched
    }

    private var pending: Runnable? = null

    @Synchronized
    fun onDispatched(dispatched: Boolean): Boolean {
        if (!dispatched || !isVisible()) return dispatched
        cancel()
        val task = object : Runnable {
            override fun run() = synchronized(this@ActionLabelRefresh) {
                // 取消或被新操作替换的旧回调，即使已出队，也不能执行。
                if (pending !== this) return@synchronized
                pending = null
                if (isVisible()) refresh()
            }
        }
        pending = task
        postDelayed(task, 1500L)
        return dispatched
    }

    @Synchronized
    fun cancel() {
        pending?.let(remove)
        pending = null
    }
}

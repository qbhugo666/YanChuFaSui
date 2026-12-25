package com.voicecontrol.app

/** 2026-10-01：数字改号提案只属于发起句与屏幕实际绘制的目标集合。 */
internal object NumberReviewContext {
    data class Snapshot(val windowId: Int, val packageName: String, val targets: List<String>,
                        val sliderNumbers: Set<Int> = emptySet())
    data class Request(val uid: String, val generation: Int, val snapshot: Snapshot?)
    data class Live(val uid: String, val generation: Int, val enabled: Boolean,
                    val active: Boolean, val normalMode: Boolean, val snapshot: Snapshot?)

    fun rejection(request: Request?, live: Live): String? = when {
        request == null -> "missing_request"
        !live.enabled -> "enhanced_off"
        else -> targetRejection(request, live)
    }

    /** 文字同音和本机补听也要核对目标，与可选的声音分类器开关无关。 */
    fun targetRejection(request: Request?, live: Live): String? = when {
        request == null -> "missing_request"
        !live.active -> "session_inactive"
        !live.normalMode -> "protected_mode"
        request.uid.isBlank() || request.uid != live.uid -> "stale_utterance"
        request.generation != live.generation -> "stale_session"
        request.snapshot == null || live.snapshot == null -> "snapshot_unavailable"
        request.snapshot.targets.isEmpty() -> "snapshot_empty"
        request.snapshot != live.snapshot -> "snapshot_changed"
        else -> null
    }
}

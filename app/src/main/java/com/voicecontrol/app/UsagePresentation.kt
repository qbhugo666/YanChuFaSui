package com.voicecontrol.app

import org.json.JSONObject

/** 只展示本句的识别与派发结果。系统接收动作后，目标应用是否真的变化仍需另行核对。 */
internal data class UsagePresentation(val state: State, val title: String?) {
    enum class State(val label: String?) {
        NORMAL(null), MISSED("未识别指令"), BLOCKED("未执行"), FAILED("执行失败")
    }

    companion object {
        private val notExecuted = Regex("""（未执行）(?=(?:（[^（）]*）)?$)""")
        fun from(entry: UsageLog.Entry): UsagePresentation {
            val title = FeedbackText.result(entry.text)
            val status = if (entry.uid.isBlank() || entry.speechAudit.isBlank()) null else runCatching {
                JSONObject(entry.speechAudit).takeIf { it.optString("uid") == entry.uid }
                    ?.optJSONObject("outcome")?.optString("status")
            }.getOrNull()
            // 旧记录只认格式固定的状态。按钮名和听写原文中也可能有「失败」「未执行」等字。
            val state = when {
                status == "failed" -> State.FAILED
                status == "rejected" -> State.BLOCKED
                status == "accepted" -> State.NORMAL
                title == "未找到输入框" || title == "网格细分失败" -> State.FAILED
                notExecuted.containsMatchIn(title) || title == FeedbackText.NO_REPEAT ||
                    title == FeedbackText.SOURCE_NOT_FOUND || title == FeedbackText.VOLUME_PROTECTION ||
                    title == "删除字数超出范围" -> State.BLOCKED
                status == "no_action" && entry.text.isNotBlank() -> State.BLOCKED
                status == "no_action" || title == "未触发操作" -> State.MISSED
                else -> State.NORMAL
            }
            val display = if (state == State.NORMAL) title else title.replace(notExecuted, "")
            return UsagePresentation(state, display.takeUnless {
                it.isBlank() || it == "未触发操作" || it == state.label
            })
        }
    }
}

package com.voicecontrol.app

import android.text.InputType

/** 小助手聊天和取图共用的输入状态。音频上传、文字写入和窗口归属各自另行核对。 */
internal enum class LabChatInput(val message: String?, val recheck: Boolean = false) {
    CLEAR(null),
    PRIVATE("请先离开敏感输入框"),
    WINDOW("暂时读不到当前窗口，请稍后再说", true),
    FOCUS("输入焦点刚刚变了，请再说一次", true),
    KEYBOARD("暂时无法确认输入框，请先收起键盘", true),
    UNAVAILABLE("暂时无法核对输入状态，请稍后再说", true);

    companion object {
        fun password(type: Int): Boolean {
            val variation = type and InputType.TYPE_MASK_VARIATION
            return when (type and InputType.TYPE_MASK_CLASS) {
                InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
                else -> false
            }
        }

        /** 聚焦的桌面图标、列表或容器不是编辑器。即使键盘收起，密码框也必须拦截。 */
        fun decide(privateField: Boolean, editor: Boolean, keyboard: Boolean, imeType: Int,
                   protectedIme: Boolean, focusReliable: Boolean): LabChatInput = when {
            privateField || password(imeType) || protectedIme -> PRIVATE
            !focusReliable -> FOCUS
            !editor && keyboard -> KEYBOARD
            else -> CLEAR
        }
    }
}

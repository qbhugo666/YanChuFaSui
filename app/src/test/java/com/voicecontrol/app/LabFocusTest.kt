package com.voicecontrol.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LabFocusTest {
    @Test fun protectedEditorHintsAndIdsStayLocal() {
        for (value in listOf("输入密码", "验 证 码", "请输入 API Key", "密钥", "auth_code",
            "one-time-code", "login_password", "verifyCode", "sms_otp_input", "PIN", "CVV",
            "安全码", "cardNumber", "identity_pwd", "a".repeat(257))) {
            assertTrue(value, LabFocus.sensitiveHint(value))
        }
        for (value in listOf(null, "", "搜索", "说点什么", "输入消息", "评论", "message_input",
            "chat_content", "shopping", "hotpost", "spinning")) {
            assertFalse(value, LabFocus.sensitiveHint(value))
        }
    }

    @Test fun invalidSelectionOrDifferentEndCannotReuseCapturedEditor() {
        val node = Any()
        fun focus(start: Int, end: Int) = LabFocus(node, 2, "app", "内容", start, end)
        assertTrue(focus(0, 2).matches(node, 2, "app", "内容", 0, 2))
        assertFalse(focus(0, 2).matches(node, 2, "app", "内容", 0, 1))
        for ((start, end) in listOf(-1 to -1, 2 to 1, 0 to 3)) {
            assertFalse(focus(start, end).matches(node, 2, "app", "内容", start, end))
        }
    }
}

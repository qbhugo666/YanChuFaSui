package com.voicecontrol.app

import android.text.InputType
import org.junit.Assert.*
import org.junit.Test

class LabChatInputTest {
    private fun check(sensitive: Boolean = false, editor: Boolean = false, keyboard: Boolean = false,
                      type: Int = 0, secret: Boolean = false, stable: Boolean = true) =
        LabChatInput.decide(sensitive,editor,keyboard,type,secret,stable)

    @Test fun launcherWithNoKeyboardAndNoEditorCanChat() {
        assertEquals(LabChatInput.CLEAR,check(type = InputType.TYPE_NULL))
        assertNull(check().message)
        assertFalse(check().recheck)
    }

    @Test fun ordinaryTextFieldCanUseChatWithOrWithoutKeyboard() {
        for (shown in listOf(true,false)) {
            assertEquals(LabChatInput.CLEAR,check(editor = true, keyboard = shown, type = 0x20001))
            assertEquals(LabChatInput.CLEAR,check(editor = true, keyboard = shown, type = InputType.TYPE_CLASS_NUMBER))
        }
    }

    @Test fun hiddenKeyboardWithLastOrdinaryInputTypeDoesNotBlockTheLauncher() {
        assertEquals(LabChatInput.CLEAR,check(type = InputType.TYPE_CLASS_TEXT))
    }

    @Test fun passwordsRemainBlockedEvenWhenKeyboardHiddenAndFocusUnclear() {
        for (type in listOf(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)) {
            for (shown in listOf(true,false)) {
                assertEquals(LabChatInput.PRIVATE,check(keyboard = shown,type = type))
                assertEquals(LabChatInput.PRIVATE,check(editor = true,keyboard = shown,type = type, stable = false))
            }
        }
    }

    @Test fun markedFieldsAndOneTimeCodesAreNeverRetried() {
        for (blocked in listOf(check(sensitive = true),check(editor = true,sensitive = true,stable = false),
            check(editor = true, type = 1, secret = LabFocus.sensitiveHint("验证码")),
            check(editor = true, type = 1, secret = LabFocus.sensitiveHint("API Key")))) {
            assertEquals(LabChatInput.PRIVATE,blocked)
            assertFalse(blocked.recheck)
        }
    }

    @Test fun unknownStateDoesNotAllowRequestsOrClaimAPassword() {
        for (blocked in listOf(check(keyboard = true),check(stable = false),
            LabChatInput.WINDOW, LabChatInput.UNAVAILABLE)) {
            assertNotNull(blocked.message)
            assertTrue(blocked.recheck)
            assertFalse(blocked.message.orEmpty().contains("敏感"))
        }
    }
}

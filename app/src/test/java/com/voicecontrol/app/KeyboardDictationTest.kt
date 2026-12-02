package com.voicecontrol.app

import android.text.InputType
import org.junit.Assert.*
import org.junit.Test

class KeyboardDictationTest {
    @Test fun acceptsObservedFlutterMultilineEditor() {
        assertTrue(KeyboardDictation.canWrite(0x20001))
    }

    @Test fun ignoresDummyEditorsNumbersAndPasswords() {
        for (type in listOf(InputType.TYPE_NULL, InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) {
            assertFalse(KeyboardDictation.canWrite(type))
        }
    }
}

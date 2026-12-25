package com.voicecontrol.app

import java.io.File
import javax.crypto.KeyGenerator
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class LabSettingsTest {
    @Test fun keyInputRejectsIncompleteOrCombinedCredentials() {
        for (bad in listOf("", "1234567", "token demo", "abcdefg\nhi", "abc\u0000defgh",
            "请粘贴 API Key", "a".repeat(513), "sk-12345\r\nX-Header: foo"))
            assertFalse(LabKey.valid(bad))
        for (good in listOf("TEST_1+2", "not-real-demo.id/a+b=", "x".repeat(512)))
            assertTrue(LabKey.valid(good))
    }

    @Test fun roundTripUsesSeparateProviderNamesAndDoesNotAcceptUnrelatedFiles() {
        val sample = "example-key-for-test-only"
        val testKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val ai = LabSettings.Service.AI.alias
        val speech = LabSettings.Service.SPEECH.alias
        val sealed = LabKey.seal(testKey, ai, sample)
        assertEquals(sample, LabKey.open(testKey, ai, sealed))
        assertNull(LabKey.open(testKey, speech, sealed))
        assertNull(LabKey.open(testKey, ai, sample.toByteArray()))
        assertNull(LabKey.open(testKey, ai, byteArrayOf()))
        assertNull(LabKey.open(testKey, ai, sealed.copyOf(sealed.size - 1)))
        assertNull(LabKey.open(testKey, ai, ByteArray(LabKey.MAX_BYTES + 1)))
        assertFalse(sealed.contentEquals(LabKey.seal(testKey, ai, sample)))
    }

    private val res = listOf("src/main/res", "app/src/main/res").map(::File).first { it.isDirectory }

    private fun views(layout: String): List<Element> {
        val all = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(res.resolve("layout/$layout.xml")).getElementsByTagName("*")
        return (0 until all.length).map { all.item(it) as Element }
    }

    private fun List<Element>.control(name: String) =
        single { it.getAttribute("android:id") == "@+id/$name" }

    @Test fun onlyOneSecretFieldAndNoSavedOrUndoableContents() {
        val popup = views("dialog_lab")
        val input = popup.single { it.tagName == "EditText" }
        assertEquals(input, popup.control("lab_key"))
        assertTrue(input.getAttribute("android:inputType").contains("textPassword"))
        assertTrue(input.getAttribute("android:inputType").contains("textNoSuggestions"))
        assertEquals("false", input.getAttribute("android:saveEnabled"))
        assertEquals("false", input.getAttribute("android:allowUndo"))
        assertFalse(input.hasAttribute("android:text"))
        assertNotNull(popup.control("lab_cancel"))
        assertNotNull(popup.control("lab_agree"))
    }

    @Test fun existingAiConsentNeverEnablesConversationEvenOnTextOnlyDevices() {
        val ai = LabSettings.Service.AI
        val speech = LabSettings.Service.SPEECH
        val old = setOf("ai", "vision", "screen_task_v2", "speech", "speech_auto_v1")
        assertEquals("voicecontrol.lab.ai.v1", ai.alias)
        for (supported in listOf(false, true)) {
            assertFalse(ai.approved(supported, old::contains))
            assertTrue(speech.approved(supported, old::contains))
            val approved = setOf(ai.id, ai.consentKey(supported))
            assertTrue(ai.approved(supported, approved::contains))
            assertFalse(speech.approved(supported, approved::contains))
            assertFalse(ai.approved(supported, (approved - ai.id)::contains))
            assertFalse(ai.approved(supported, setOf(ai.id)::contains))
            assertFalse(speech.approved(supported, setOf(speech.id)::contains))
            assertFalse(speech.approved(supported, setOf(speech.consentKey(supported))::contains))
        }
    }

    @Test fun systemUpgradeCannotExpandTextConsentToScreenshots() {
        val ai = LabSettings.Service.AI
        val textOnly = setOf(ai.id, ai.consentKey(false))
        assertTrue(ai.approved(false, textOnly::contains))
        assertFalse(ai.approved(true, textOnly::contains))
        assertTrue(ai.approved(true, setOf(ai.id, ai.consentKey(true))::contains))
    }

    @Test fun approvalDescribesTheCurrentScopeAndCostBeforeEnabling() {
        val strings = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(res.resolve("values/lab.xml")).getElementsByTagName("string")
        val labels = (0 until strings.length).map { strings.item(it) as Element }
            .associate { it.getAttribute("name") to it.textContent }
        val common = labels.getValue("lab_ai_consent")
        for (term in listOf("DeepSeek", "识别", "最近几轮", "退出助手", "清除", "隐私", "停止操作"))
            assertTrue(term, common.contains(term))
        val limited = common.format(labels.getValue("lab_ai_text_consent"))
        assertTrue(limited.contains("不发送画面"))
        val screen = common.format(labels.getValue("lab_ai_screen_consent"))
        for (term in listOf("当前应用", "一张", "无需先说", "实时操作", "连续看屏"))
            assertTrue(term, screen.contains(term))
        for (hint in listOf("lab_key_privacy", "lab_permission_hint"))
            assertTrue(labels.getValue(hint).contains("费用"))
    }

    @Test fun labsAreConfinedToSettingsWithOneSwitchPerProvider() {
        val settings = views("activity_settings")
        assertTrue(settings.indexOf(settings.control("row_lab")) > settings.indexOf(settings.control("row_config_import")))
        assertTrue(views("activity_main").none { it.getAttribute("android:id") == "@+id/row_lab" })
        val page = views("activity_lab")
        assertNotNull(page.control("btn_back"))
        assertNotNull(page.control("lab_speech"))
        assertNotNull(page.control("lab_ai"))
        val card = views("lab_card")
        assertEquals("gone", card.control("lab_guide").getAttribute("android:visibility"))
        assertEquals("Button", card.control("lab_help").tagName)
        assertEquals("gone", card.control("lab_assistant").getAttribute("android:visibility"))
        assertEquals("gone", card.control("lab_screen_guide").getAttribute("android:visibility"))
        val toggle = card.single { it.tagName == "Switch" }
        assertEquals(toggle, card.control("lab_toggle"))
        assertNotEquals("true", toggle.getAttribute("android:checked"))
        assertEquals("@style/LabSwitch", toggle.getAttribute("style"))
        assertEquals(2, page.count { it.getAttribute("layout") == "@layout/lab_card" })
        assertTrue((card + page).none { it.tagName == "EditText" })
    }
}

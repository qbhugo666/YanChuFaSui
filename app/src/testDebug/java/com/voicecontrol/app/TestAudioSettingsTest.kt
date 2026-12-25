package com.voicecontrol.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

class TestAudioSettingsTest {
    @Test fun recreatingThePageCannotRestoreAnOldSwitchValueOverTheUsersChoice() {
        // 页面重建时，开关只从已保存的用户选择初始化。旧视图状态会再次触发切换监听器。
        val layout = File("src/debug/res/layout/test_audio_card.xml")
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(if (layout.isFile) layout else File("app", layout.path)).getElementsByTagName("*")
        val toggle = (0 until nodes.length).map { nodes.item(it) as Element }
            .single { it.getAttribute("android:id").substringAfter('/') == "test_audio_toggle" }
        assertEquals("测试录音开关须禁用视图状态恢复", "false", toggle.getAttribute("android:saveEnabled"))
    }
}

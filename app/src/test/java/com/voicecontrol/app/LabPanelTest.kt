package com.voicecontrol.app

import org.junit.Assert.*
import org.junit.Test

class LabPanelTest {
    @Test fun recordFromUserWordsOpensControlsThenTargetsRecording() {
        for (text in listOf("帮我打开录屏","打开屏幕录制","开启屏幕录像","你帮我开始录屏吧",
            "打开右上角控制中心，再点击摄像机图标","打开右上角的控制中心，然后再去点击那个摄像机的图标",
            "帮我打开控制中心，再点一下录屏按钮","点击控制中心里的录屏图标")) {
            val request = requireNotNull(LabPanel.request(text)) { text }
            assertTrue(text,request.open)
            assertFalse(text,request.read)
            assertEquals(text,LabPanel.RECORD,request.target)
        }
    }

    @Test fun visibleControlsCanBeNamedWithoutRepeatingThePanelName() {
        for (text in listOf("点击摄像机的图标","看屏幕，帮我点一下那个录像机图标","帮我点击录屏")) {
            val request = requireNotNull(LabPanel.request(text)) { text }
            assertEquals(LabPanel.RECORD,request.target)
            assertFalse(text,request.open)
        }
        assertEquals(LabPanel.Request(true),LabPanel.request("帮我打开右上角的控制中心"))
        assertEquals("手电筒", LabPanel.request("打开控制中心，点击手电筒")?.target)
        assertEquals(LabPanel.Request(false,"蓝牙",enable=true),LabPanel.request("帮我打开蓝牙"))
        assertEquals(LabPanel.Request(false,read=true),LabPanel.request("屏幕上有什么"))
    }

    @Test fun questionsAndOtherModesCannotAuthorizeRecording() {
        for (text in listOf("告诉我怎么打开录屏","帮我打开录屏吗","不要打开录屏","刚才我打开录屏了",
            "如果我让你打开录屏","打开录屏？","打开微信","点击编号6","点击6","点击二","说一下这个功能",
            "帮我打开录屏，然后帮我确认","自动授权","打开相机","帮我打开控制中心然后点击允许")) {
            assertNull(text,LabPanel.request(text))
        }
    }

    @Test fun oneSwitchCanHaveSeveralNamesAndRepeatedStateButNeverTargetsTheCamera() {
        assertEquals("屏幕录制",LabPanel.name("录屏，按钮"))
        assertEquals("屏幕录制",LabPanel.name("Screen recorder, off"))
        assertTrue(LabPanel.recordById("qs_screen_record_tile"))
        assertTrue(LabPanel.active("屏幕录制，录制中"))
        assertFalse(LabPanel.active("屏幕录制，已关闭"))
        val record = LabPanel.Tile(LabPanel.RECORD,423,1955,false)
        val all = listOf(record,record.copy(on=true),record.copy(name="相机"),record.copy(name="私密网络名"))
        assertEquals(listOf(record.copy(on=true)),LabPanel.targets(all,LabPanel.RECORD))
        assertEquals(2,LabPanel.targets(all + record.copy(x=80),LabPanel.RECORD).size)
        assertEquals("控制中心里有屏幕录制",LabPanel.summary(all))
    }

    @Test fun fallbackRootMustStillBelongToTheSameSystemPanel() {
        assertTrue(LabPanel.panelRoot(12,12,"com.android.systemui"))
        assertTrue(LabPanel.panelRoot(12,12,"miui.systemui.plugin"))
        assertFalse(LabPanel.panelRoot(12,13,"com.android.systemui"))
        assertFalse(LabPanel.panelRoot(12,12,"com.miui.home"))
        assertFalse(LabPanel.panelRoot(-1,-1,"com.android.systemui"))
    }

    @Test fun unnamedContainersAreTransparentButUntrustedButtonsAreNot() {
        fun kind(owner: String?, id: String = "", click: Boolean = false) =
            LabPanel.kind(owner,id,"android.widget.FrameLayout",click,false,false)
        assertEquals(LabPanel.NodeKind.CONTAINER,kind(null))
        assertEquals(LabPanel.NodeKind.SKIP,kind(null,click=true))
        assertEquals(LabPanel.NodeKind.SKIP,kind("other.package","qs_tile"))
        assertEquals(LabPanel.NodeKind.SKIP,kind(null,"expandable_notification_row"))
        assertEquals(LabPanel.NodeKind.SKIP,kind("com.android.systemui","media_player"))
    }

    @Test fun tileLabelInheritsTheActualSwitchPositionEvenIfTheLabelIsClickable() {
        val owner = "com.android.systemui"
        assertEquals(LabPanel.NodeKind.TILE,LabPanel.kind(owner,"","android.widget.Switch",false,false,false))
        assertEquals(LabPanel.NodeKind.TILE,LabPanel.kind(owner,"qs_tile","TileView",false,false,false))
        assertEquals(LabPanel.NodeKind.LABEL,LabPanel.kind(owner,"tile_label","TextView",true,false,true))
        assertEquals(LabPanel.NodeKind.LABEL,LabPanel.kind(owner,"qs_tile_icon","ImageButton",true,false,true))
        assertEquals(LabPanel.NodeKind.LABEL,LabPanel.kind(owner,"qs_tile_layout","FrameLayout",false,false,false))
    }
}

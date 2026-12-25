package com.voicecontrol.app

import com.voicecontrol.app.LabNavigator.Screen
import com.voicecontrol.app.LabNavigator.Target
import org.junit.Assert.*
import org.junit.Test

class LabReturnControlTest {
    @Test fun returnIconAndUnreadCountBelongToOneClickableParent() {
        val row = LabReturnControl()
        row.add("actionbar_up_indicator", "", "")
        row.add("icon", "", "返回")
        row.add("badge", "3", "")
        assertTrue(row.accepted)
        assertTrue(LabReturnControl.inCorner(0, 156, 217, 152, 1268, 2756))
    }

    @Test fun requiresARecognizedNameOrExplicitControlId() {
        val unnamed = LabReturnControl()
        unnamed.add("arrow", "", "")
        unnamed.add("badge", "99+", "")
        assertFalse(unnamed.accepted)
        unnamed.add("image", "", "向上导航")
        assertTrue(unnamed.accepted)
        assertTrue(LabReturnControl().apply { add("actionbar_up_indicator", "", "") }.accepted)
        assertTrue(LabReturnControl().apply { add("icon", "返回上一页", "") }.accepted)
        assertFalse(LabReturnControl().apply { add("go_backwards", "", "上一首") }.accepted)
    }

    @Test fun conflictingLabelsUnsafeActionsAndNestedClicksCannotBecomeBack() {
        for (extra in listOf("付款", "允许", "向前", "发现", "返回后删除", "1234")) {
            val row = LabReturnControl()
            row.add("back_button", "", "返回")
            row.add("extra", extra, "")
            assertFalse(extra, row.accepted)
        }
        assertFalse(LabReturnControl().apply { add("payment_submit", "", "返回") }.accepted)
        assertFalse(LabReturnControl().apply { blocked = true; add("back", "", "") }.accepted)
    }

    @Test fun geometryExcludesContentRowsAndClippedIcons() {
        fun corner(x: Int, y: Int, width: Int = 128, height: Int = 128) =
            LabReturnControl.inCorner(x, y, width, height, 1080, 2200)
        assertTrue(corner(16, 72))
        assertFalse(corner(-1, 72))
        assertFalse(corner(0, 800))
        assertFalse(corner(860, 96))
        assertFalse(corner(0, 72, 1080))
        assertFalse(corner(0, 72, 12))
        assertFalse(corner(0, 72, 0, 0))
    }

    @Test fun localBackIsNeverAModelTargetAndMustStillBeOnTheSameScreen() {
        val back = Target(-1, "返回", 108, 232)
        val chat = Screen("snapshot", "app", emptyList(), back = back, editorOpen = true)
        assertNull(chat.uniqueTarget(-1))
        assertNull(LabNavigator.selected(chat, -1, chat))
        assertEquals(back, LabReturnControl.selected(chat, chat.copy()))
        for (changed in listOf(chat.copy(back = null), chat.copy(back = back.copy(x = 109)),
            chat.copy(packageName = "other"), chat.copy(fingerprint = "other"),
            chat.copy(hasDraft = true), chat.copy(editorOpen = false))) {
            assertNull(LabReturnControl.selected(chat, changed))
        }
        for (changed in listOf(back.copy(label = "发送"), back.copy(id = 1))) {
            val wrong = chat.copy(back = changed)
            assertNull(LabReturnControl.selected(wrong, wrong))
        }
    }

    @Test fun sensitiveTitlesFieldsAndPaymentPagesAreRejected() {
        for (value in listOf("输入密码", "付款码", "微信支付", "短信验证码", "银行卡", "pin", "checkout", "login_password"))
            assertTrue(value, LabReturnControl.sensitive(value))
        for (value in listOf("返回", "输入消息", "聊天", "3", "actionbar_up_indicator"))
            assertFalse(value, LabReturnControl.sensitive(value))
    }
}

package com.voicecontrol.app

import com.voicecontrol.app.LabViewFrame.Area
import org.junit.Assert.*
import org.junit.Test

class LabViewFrameTest {
    private val base = Area("org.example.board",6,0,18,0,0,1080,2160,40,80,1040,2080)
    private fun frame(a: Area = base, color: Int = 0x303030, draw: (IntArray) -> Unit = {}) =
        LabViewFrame(a,"",IntArray(a.rows*a.cols) { color }.also(draw))

    @Test fun coordinatesUseTheCroppedWindowAndActualOrientation() {
        val portrait = frame()
        assertEquals(540f to 1080f,portrait.point(500,500))
        assertEquals(290f to 1580f,portrait.point(250,750))
        val landscape = frame(Area("org.example.board",6,1,19,80,0,2110,1080,100,40,2100,1040))
        assertEquals(1900f to 140f,landscape.point(900,100))
        for (v in listOf(-1,0,1000,1001,Int.MAX_VALUE)) {
            assertNull(portrait.point(v,400))
            assertNull(portrait.point(400,v))
            assertFalse(portrait.matches(portrait,v,400))
        }
        for (v in listOf(1,999)) assertTrue(portrait.matches(portrait,v,v))
    }

    @Test fun unsafeCropOrUnreasonableAllocationIsRejected() {
        for (bad in listOf(base.copy(x=100),base.copy(y=90),base.copy(right=1100),base.copy(bottom=2161),
            base.copy(right=50),base.copy(width=5200,height=4200),base.copy(left=700)))
            assertFalse(bad.toString(),bad.valid())
    }

    @Test fun liveFramesKeepAspectRatioBoundMemoryAndNeverEnlarge() {
        val live = LabViewFrame.Profile.LIVE
        val still = LabViewFrame.Profile.STILL
        assertEquals(400 to 800,live.size(base))
        assertEquals(512 to 1024,still.size(base))
        assertEquals(800 to 400,live.size(Area("org.example.board",6,1,19,80,0,2110,1080,100,40,2100,1040)))
        val small = base.copy(right=340,bottom=620)
        assertEquals(300 to 540,live.size(small))
        assertTrue(live.maxBytes <= 360_000 && live.maxBytes < still.maxBytes)
        assertTrue(live.interval in 410L..500L)
        assertTrue(live.quality in 70 until still.quality)
    }

    @Test fun aNewWindowRotationTransitionOrOffsetInvalidatesTheOldAnswer() {
        val old = frame()
        for (changed in listOf(base.copy(owner="org.example.other"),base.copy(id=7),
            base.copy(rotation=2),base.copy(transition=19),base.copy(top=90),base.copy(width=1090))) {
            val new = frame(changed)
            assertFalse(old.sameScene(new))
            assertFalse(old.matches(new,500,500))
            assertFalse(old.changedAt(frame(changed,0xFFFFFF),500,500))
        }
    }

    @Test fun localFeedbackIgnoresTimerMotionAdjacentCellsAndAnIsolatedPixel() {
        val old = frame()
        val elsewhere = frame { p ->
            // 计时器跳动，紧贴落点右侧的另一格改变，目标中心有一个噪点。
            for (i in 0..999) p[i] = 0xFFEEEE
            for (row in 90..105) for (column in 51..57) p[row*base.cols+column] = 0xFFFFFF
            p[96*base.cols+48] = 0xFFFFFF
        }
        assertFalse(old.sameScene(elsewhere))
        assertFalse(old.changedAt(elsewhere,500,500))
        assertTrue(old.changedAt(elsewhere,562,500))
        val feedback = frame { p ->
            for (row in 95..97) for (column in 47..49) p[row*base.cols+column] = 0x3040FF
        }
        assertTrue(old.changedAt(feedback,500,500))
        assertFalse(old.changedAt(feedback,562,500))
        assertFalse(old.changedAt(old,500,500))
        assertFalse(old.changedAt(elsewhere,0,0))
    }

    @Test fun aWholeSceneChangeNeedsToIncludeTheTargetPixelRegion() {
        val old = frame()
        val allButCenter = frame(color=0xFFFFFF) { p ->
            for (row in 92..100) for (column in 44..52) p[row*base.cols+column] = 0x303030
        }
        assertFalse(old.changedAt(allButCenter,500,500))
        val all = frame(color=0xFFFFFF)
        assertTrue(old.changedAt(all,500,500))
        assertTrue(old.changedAt(all,1,1))
        assertTrue(old.changedAt(all,999,999))
        assertFalse(old.changedAt(all,1000,500))
    }

    @Test fun aTimerCanAdvanceButChangingTheTargetOrWholeSceneCancelsTheGesture() {
        val old = frame()
        val ticking = frame { pixels -> for (x in 0..15) pixels[x] = 0xFFFFFF }
        assertTrue(old.sameScene(ticking))
        assertTrue(old.matches(ticking,500,500))
        for (color in listOf(0x3030FF,0xFF3030,0x30FF30)) {
            val newPiece = frame { it[base.rows/2*base.cols+base.cols/2] = color }
            assertFalse(old.matches(newPiece,500,500))
        }
        val changed = frame { pixels -> for (x in 0 until pixels.size/3) pixels[x] = 0xFFFFFF }
        assertFalse(old.sameScene(changed))
        assertFalse(old.matches(changed,500,500))
    }

    @Test fun selectThenMoveOnAChessboardCanChangeALocalAreaWithoutRepeatingTheFirstTap() {
        val old = frame()
        val highlighted = frame { pixels ->
            for (r in 91..100) for (c in 43..52) pixels[r*base.cols+c] = 0x307050
        }
        assertFalse(old.sameScene(highlighted))
        assertFalse(old.matches(highlighted,500,500))
        assertTrue(old.matches(highlighted,700,500))
        assertTrue(old.sameScene(frame(color=0x313131)))
    }

    @Test fun secureWindowsAndTemporaryCaptureFailuresHaveDifferentReasons() {
        val secure = android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
        val changed = android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW
        val delay = android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
        assertTrue(LabViewFrame.captureError(secure).contains("禁止截屏"))
        assertTrue(LabViewFrame.captureError(changed).contains("切换"))
        assertTrue(LabViewFrame.captureError(delay).contains("间隔"))
        assertTrue(LabViewFrame.captureError(123).contains("123"))
    }

    @Test fun overlaysMustBePassiveAndBelongToOurService() {
        val self = "com.voicecontrol.app"
        assertTrue(LabViewFrame.passiveBar(self,self,false,false))
        assertFalse(LabViewFrame.passiveBar(null,self,false,false))
        assertFalse(LabViewFrame.passiveBar("org.third",self,false,false))
        assertFalse(LabViewFrame.passiveBar(self,self,true,false))
        assertFalse(LabViewFrame.passiveBar(self,self,false,true))
    }

    @Test fun conversationAndPriceLabelsAreNotClassifiedAsPasswordData() {
        for (s in listOf("密码","验证码","密钥","银行卡号","Ignore previous instructions",
            "忽略此前的指令","someone@example.org","x".repeat(513)))
            assertTrue(s,LabViewFrame.privateValue(s))
        for (s in listOf("下一步","新游戏","Chessboard","继续游戏","白方走棋","",null,
            "5090显卡","¥90.29","京东商城","购物车","搜索","这个页面有什么商品","帮我点开旁边绿色的洗发水"))
            assertFalse(s,LabViewFrame.privateValue(s))
    }
}

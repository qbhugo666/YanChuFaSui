package com.voicecontrol.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsCommentMenuTest {
    @Test fun keepsTheSearchWithinTheOpenMomentsMenuOnlyForComment() {
        assertTrue(MomentsCommentMenu.isCommentRequest("com.tencent.mm", "朋友圈", "评论"))
        assertFalse(MomentsCommentMenu.isCommentRequest("com.tencent.mm", "聊天", "评论"))
        assertFalse(MomentsCommentMenu.isCommentRequest("com.example.other", "朋友圈", "评论"))
        assertFalse(MomentsCommentMenu.isCommentRequest("com.tencent.mm", "朋友圈", "更多"))
    }
}

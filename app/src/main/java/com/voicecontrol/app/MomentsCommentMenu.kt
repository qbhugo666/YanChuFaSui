package com.voicecontrol.app

internal object MomentsCommentMenu {
    // 朋友圈正文的「评论」可能是打开菜单的入口；菜单打开后只在菜单里找。
    fun isCommentRequest(packageName: String?, pageTitle: String?, text: String): Boolean =
        packageName == "com.tencent.mm" && pageTitle == "朋友圈" && text == "评论"
}

package com.voicecontrol.app

import android.app.Activity
import android.content.Context

/** 正式构建不包含测试录音界面、采样和文件实现。 */
@Suppress("UNUSED_PARAMETER")
internal class TestAudio(context: Context, level: Int) {
    fun frame(raw: ShortArray, filtered: FloatArray, daily: Boolean) = Unit
    fun close() = Unit
    companion object {
        fun attachIndicator(row: android.widget.LinearLayout) = Unit
        fun attach(activity: Activity) = Unit
        fun notification(context: Context, text: String) = text
    }
}

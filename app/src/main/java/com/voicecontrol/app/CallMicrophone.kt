package com.voicecontrol.app

import android.media.AudioManager

internal enum class CallMicrophone {
    DAILY, SHARED, YIELD;

    companion object {
        fun select(mode: Int, sdk: Int, accessibilityReady: Boolean): CallMicrophone {
            if (mode == AudioManager.MODE_NORMAL) return DAILY
            // 来电响铃、系统电话、网络通话和厂商未知模式均优先让出通话通道。
            return if (sdk >= 29 && accessibilityReady) SHARED else YIELD
        }
    }
}

internal class CallEndDelay {
    private var normalSince: Long? = null

    fun remaining(current: CallMicrophone, desired: CallMicrophone, now: Long): Long {
        if (current != CallMicrophone.SHARED || desired != CallMicrophone.DAILY) {
            normalSince = null
            return 0L
        }
        val since = normalSince ?: now
        normalSince = since
        return (1200L - (now - since)).coerceAtLeast(0L)
    }
}

/** Some devices conceal other recorders. Only infer that a peer left if we saw it first. */
internal class SharedCapturePolicy {
    var sharing = false
        private set
    private var sawPeer = false
    private var keyboardOnly = false

    fun decide(eligible: Boolean, keyboard: Boolean, silenced: Boolean,
               recordingCount: Int?): Boolean {
        if (!eligible) return reset()
        if (!sharing && silenced) {
            sharing = true
            keyboardOnly = keyboard
        }
        if (sharing && !keyboard && !silenced &&
            ((keyboardOnly && (recordingCount ?: 0) <= 1) || (sawPeer && recordingCount == 1))) return reset()
        if (!keyboard && silenced) keyboardOnly = false
        if (sharing && recordingCount != null && recordingCount > 1) sawPeer = true
        return sharing
    }

    fun reset(): Boolean {
        sharing = false
        sawPeer = false
        keyboardOnly = false
        return false
    }

}

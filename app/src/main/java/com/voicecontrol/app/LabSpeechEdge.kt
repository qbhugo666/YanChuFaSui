package com.voicecontrol.app

/** 录音线程独占。一次说话只暂停起音当时已有的任务，不能让尾音暂停刚创建的任务。 */
internal class LabSpeechEdge {
    enum class Event { NONE, START, ONGOING }

    // 刚进入助手或切换收音来源时，首帧可能还是上一句的尾音。先见到安静才认下一次开口。
    private var speaking = true
    private var pausedOwner: Any? = null
    private var elapsedSamples = 0

    fun reset() {
        speaking = true
        pausedOwner = null
        elapsedSamples = 0
    }

    fun frame(owner: Any?, voice: Boolean, samples: Int): Event {
        val onset = voice && !speaking
        speaking = voice
        if (!voice || owner == null) {
            pausedOwner = null
            return Event.NONE
        }
        if (onset) {
            pausedOwner = owner
            elapsedSamples = 0
            return Event.START
        }
        if (pausedOwner !== owner) {
            pausedOwner = null
            return Event.NONE
        }
        // 16 kHz，每 100 ms 给同一段已暂停的任务续期。停声后交给助手等候解码结果。
        elapsedSamples += samples
        if (elapsedSamples < 1_600) return Event.NONE
        elapsedSamples %= 1_600
        return Event.ONGOING
    }
}

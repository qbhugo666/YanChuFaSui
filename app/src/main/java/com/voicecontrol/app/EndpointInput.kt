package com.voicecontrol.app

import kotlin.math.abs

/**
 * 2026-12-26 实机夜间录音会在微弱底噪与整块数字静音间反复切换。
 * Silero 在这种静音中仍会判定有人声，甚至把两次操作连成数秒的一句。
 * 只给两个断句器一份稳定的静音参照。录音、音量、补听和转写均使用原采样。
 */
internal class EndpointInput(level: Int, private val mediaActive: () -> Boolean) {
    companion object {
        private const val FRAME = SoftSpeech.SLICE
        private const val UNIT = 1f / 32768f
        // 两秒内至少四次从底噪跌至数字静音。零星停顿不应改变原有的断句。
        private const val INTERVAL = 2 * 16000
        private const val DROPS = 4
        // 用增益后的 20 ms 音量识别清楚的发声。没有发声时，不改变下一句的起点。
        private const val AUDIBLE_RMS = .018f
        // 只在较轻尾音后的两倍正常停顿内开始修正。一次连续静音最迟在强音后 1.3 s 结束修正。
        // 两道都是有效期，不会让识别额外等待。
        private const val MAX_TAIL = 1300 * 16
        private const val RECENT_SOUND = 600 * 16
        private const val HISTORY = 8 * 16000 / FRAME
    }

    private val enabled = EndpointPreview.enabled(level)
    private val silent = FloatArray(FRAME) { UNIT }
    private var cursor = 0
    private var wasQuiet = false
    private val drops = IntArray(DROPS) { -INTERVAL }
    private var oldest = 0
    private var audibleUntil = 0
    private var tailUntil = 0

    // 原生断句器可能从一帧中间开始或结束。用绝对采样位置还原，不按数值猜哪些是原声。
    private val saved = arrayOfNulls<FloatArray>(HISTORY)
    private val starts = IntArray(HISTORY) { -1 }
    private var lastChange = 0
    private var consumed = 0

    fun reset() {
        cursor = 0
        lastChange = 0
        consumed = 0
        starts.fill(-1)
        saved.fill(null)
        forgetPattern()
    }

    private fun forgetPattern() {
        wasQuiet = false
        drops.fill(-INTERVAL)
        oldest = 0
        audibleUntil = 0
        tailUntil = 0
    }

    /** 收音线程每帧调用一次。只记录极轻的底噪转为量化后全零的时间，不把正常停顿算进去。 */
    fun detectorFrame(samples: FloatArray, local: Boolean, rms: Float = levelOf(samples)): FloatArray {
        val start = cursor
        cursor += samples.size
        if (!enabled || !local || samples.size != FRAME || start % FRAME != 0) {
            forgetPattern()
            return samples
        }
        if (rms >= AUDIBLE_RMS / 4 && rms.isFinite()) {
            if (rms >= AUDIBLE_RMS) audibleUntil = start + MAX_TAIL
            tailUntil = start + RECENT_SOUND
        }
        var peak = 0f
        for (value in samples) {
            peak = maxOf(peak, abs(value))
            if (peak > .001f) break
        }
        val blank = peak < UNIT / 2
        if (blank && wasQuiet) {
            drops[oldest] = start
            oldest = (oldest + 1) % DROPS
        }
        // 滤波后，底噪衰减到一个量化单位再归零也是一次开关。半个单位以下才视为静音。
        wasQuiet = peak >= UNIT && peak <= .001f
        if (!blank || start >= audibleUntil) return samples
        // 同一段静音内保持参照稳定。半途从参照值切回零，本身就会产生一个新的跳变。
        if (start != lastChange) {
            if (start - drops[oldest] >= INTERVAL || start >= tailUntil) return samples
            // 只在新的一段静音开始时查询播放状态。
            if (mediaActive()) {
                forgetPattern()
                return samples
            }
        }
        val slot = start / FRAME % HISTORY
        // 即使原生库超长时间不切句，也不能覆盖仍可能随主段返回的原声。
        if (starts[slot] >= 0 && starts[slot] + FRAME > consumed) return samples
        samples.copyInto(saved[slot] ?: FloatArray(FRAME).also { saved[slot] = it })
        starts[slot] = start
        lastChange = cursor
        return silent
    }

    // 真机复用收音循环已经算出的电平。离线回放按同一精度计算。
    private fun levelOf(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var square = 0.0
        for (v in samples) square += v * v
        return kotlin.math.sqrt(square / samples.size).toFloat()
    }

    /** 只有主路取走片段才能回收空间，提前转写不能消费原声。 */
    fun take(start: Int, clip: FloatArray): FloatArray {
        val result = original(start, clip)
        if (start >= 0) consumed = maxOf(consumed, start + clip.size)
        return result
    }

    /** 包括主段末尾到断句器交出它之间的静音。仅用于调试版耗时对照。 */
    fun adjustedSince(start: Int) = start >= 0 && lastChange > start

    /** 只在收音线程还原原生库交出的独立片段。预识别和最终识别各自取一次。 */
    fun original(start: Int, clip: FloatArray): FloatArray {
        if (start < 0 || lastChange <= start || clip.isEmpty()) return clip
        val end = minOf(start + clip.size, lastChange)
        var block = start / FRAME * FRAME
        while (block < end) {
            val slot = block / FRAME % HISTORY
            if (starts[slot] == block) {
                val from = maxOf(start, block)
                saved[slot]?.copyInto(clip, from - start, from - block, minOf(end - block, FRAME))
            }
            block += FRAME
        }
        return clip
    }
}

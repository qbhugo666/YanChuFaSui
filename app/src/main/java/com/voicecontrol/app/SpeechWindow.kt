package com.voicecontrol.app

import kotlin.math.abs

/**
 * 与 VAD 使用同一条采样时间轴。只在短句需要复核时截取一段连续的声音。
 * 不把前一段声音拼到 VAD 的结果上，也不改变第一次识别或等待下一帧。
 */
internal class SpeechWindow {
    companion object {
        /** 只处理用于核对的副本。先突出容易被元音盖住的清辅音，再校正说话快慢。 */
        fun articulate(samples: FloatArray, emphasis: Float, rate: Float): FloatArray {
            require(rate in .8f..1.2f && emphasis in 0f..1f && samples.size >= 2)
            fun at(i: Int): Float = if (i == 0) samples[i] else samples[i] - emphasis * samples[i - 1]
            return FloatArray((samples.lastIndex / rate).toInt()) { i ->
                val position = i * rate
                val a = minOf(position.toInt(), samples.size - 2)
                val b = at(a)
                b + (at(a + 1) - b) * (position - a)
            }
        }
    }

    // 组词改字比普通动作长。多保留一秒，仍只在内存中使用本句。
    private val ring = FloatArray(4 * 16000)
    private var cursor = 0L
    private var boundary = 0L

    fun reset() {
        ring.fill(0f)
        cursor = 0
        boundary = 0
    }

    fun push(frame: FloatArray, eligible: Boolean) {
        if (eligible) {
            val offset = (cursor % ring.size).toInt()
            val n = minOf(frame.size, ring.size - offset)
            frame.copyInto(ring, offset, 0, n)
            if (n < frame.size) frame.copyInto(ring, 0, n)
        } else {
            if (boundary < cursor) ring.fill(0f)
            boundary = cursor + frame.size
        }
        cursor += frame.size
    }

    // 以句首更早的 200ms 为背景。只有切点前 100~400ms 内有两块明显起伏、
    // 且话音延续到切点，才值得检查被截掉的开头。不向后等，也不跨过上一句。
    private fun leadingSound(start: Int, floor: Long, shortBreak: Boolean = false): Boolean {
        fun power(offset: Int): Float {
            var total = 0f
            val begin = start - offset * 800
            for (i in begin until begin + 800) {
                val sample = ring[i % ring.size]
                total += sample * sample
            }
            return total
        }
        // 如果整整丢了两个字，紧贴补听区的 200ms 也可能在说话。取本句范围内
        // 最早的一组背景样本，最多回看 800ms，但交给识别器的开头仍只有 400ms。
        val at = minOf(16, ((start - floor) / 800).toInt())
        fun backgroundAt(i: Int) = (power(i)+power(i-1)+power(i-2)+power(i-3)) * .25f
        // 连说第二遍时，最远的 200ms 可能还在上一句的尾音中。只在核实残缺音时，
        // 在切点之前 300~800ms 找连续、较安静的 200ms 作参照，不拿零散静音拼接。
        val reference = if (shortBreak) (10..at).minOf(::backgroundAt) else backgroundAt(at)
        val background = maxOf(.000008f, reference)
        if (maxOf(power(1),power(2)) < background * 4) return false
        var strong = 0
        for (i in 3..8) if (power(i) >= background * 6 && ++strong >= 2) return true
        return false
    }

    /** 个人发音核对只能使用本轮、同一模式、尚未消费的完整主段。 */
    fun owns(start: Int, primary: FloatArray): Boolean {
        if (primary.isEmpty() || start < maxOf(boundary, cursor - ring.size) ||
            start.toLong() + primary.size > cursor) return false
        return primary.indices.all { ring[(start + it) % ring.size] == primary[it] }
    }

    /** 每段都划界，即使第一遍就听懂或当前不允许复听，也不把上一句借给下一句。 */
    fun discard() { boundary = cursor }

    fun consume(start: Int, primary: FloatArray, review: Boolean, checkLead: Boolean = false,
                onset: SpeechReview.Onset? = null, checkFragment: Boolean = false): FloatArray? {
        val end = start.toLong() + primary.size
        val floor = maxOf(boundary, cursor - ring.size)
        discard()
        if (primary.isEmpty() || end > cursor || start < floor + 1600) return null
        fun precedingPeak(from: Int, to: Int = 0) =
            (start - from until start - to).maxOf { abs(ring[it % ring.size]) }
        val direction = review && onset == SpeechReview.Onset.DIRECTION
        val strongLead = (checkFragment || direction) && start >= floor + 5120 &&
            primary.maxOf { abs(it) }.let { level -> level > 0f && precedingPeak(5120) >= level * .5f }
        val fragment = checkFragment && !review && strongLead
        if (direction && !strongLead) return null
        val extended = checkLead && start >= floor + 9600 && leadingSound(start,floor)
        if (!review && !extended && !fragment) return null
        // 先按原音量、同一句尾取样。补起音不多等一帧。
        // 有效语音不能跨过上一次出段、收音切换或听写的边界。
        val early = onset.takeIf { review }
        if (early != null && early != SpeechReview.Onset.EDIT_PREFIX && primary.size > 2 * 16000) return null
        // 切点紧邻重音时保留原来的 240ms。开头很轻时多取 80ms 还原清辅音。
        // 短段还要检查再往前的 40ms。如果那里也近乎无声，不拉长前导静音。
        val adjustDelete = early == SpeechReview.Onset.DELETE && start >= floor + 5120 &&
            primary.maxOf { abs(it) }.let { level ->
                precedingPeak(640) < level * .5f &&
                    (primary.size >= 550 * 16 || precedingPeak(1280, 640) >= level * .05f)
            }
        val lead = if (adjustDelete || fragment) 5120 else early?.samples ?: if (extended) 6400 else 1600
        if (start < floor + lead) return null
        if (early?.needsLead == true && (start < floor + 9600 || !leadingSound(start, floor, shortBreak = true))) return null
        val from = start - lead
        val until = if (early != null || fragment) end.toInt() else minOf(cursor, end + 1600).toInt()
        // 逐样本核实起点。原生库复位或计数方式变化时直接沿用原识别，不猜偏移。
        var at = from % ring.size
        val clip = FloatArray(until - from)
        var peak = 0f
        for (i in clip.indices) {
            val value = ring[at]
            if (++at == ring.size) at = 0
            if (i - lead in primary.indices && primary[i - lead] != value) return null
            clip[i] = value
            peak = maxOf(peak, abs(value))
        }
        if (!peak.isFinite() || peak < .003f) return null
        if (fragment) return clip
        if (direction || adjustDelete && peak >= .05f) return articulate(clip, .92f, 1.08f)
        if (early != null && early.rate != 1f) return articulate(clip, 0f, early.rate)
        // 清辅音容易被元音盖住。仅给对齐后的第二份声音做预加重，
        // 不改录音、主识别、听写或共享收音。必须在这份声音里重新听到完整口令。
        // 很轻的声音保留原样，避免连背景噪声也被突出。
        if (peak >= .05f && early != null && early.emphasis > 0f) {
            for (i in clip.lastIndex downTo 1) clip[i] -= early.emphasis * clip[i - 1]
        }
        if (early != null) return clip
        val scale = minOf(.60f / peak, 32f)
        for (i in clip.indices) clip[i] *= scale
        return clip
    }
}

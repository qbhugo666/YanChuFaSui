package com.voicecontrol.app

import kotlin.math.exp
import kotlin.math.sqrt

/** 只给胶囊用的电平表。计算结果不参与收音、断句或触发操作。 */
internal class CapsuleMeter {
    private var floor = .00023f

    fun reset() { floor = .00023f }

    fun level(rms: Float, gain: Float, samples: Int): Float {
        if (!rms.isFinite() || rms <= 0f || gain <= 0f) return 0f
        val x = rms / gain
        val excess = x - maxOf(.00015f, floor * 1.6f)
        // 下降快、上升慢，避免把第一个字当作背景。按采样时间适配 20/100ms 两种输入。
        val rate = when {
            x < floor -> .15f
            x < floor * 2.5f -> .035f
            else -> .003f
        }
        floor += (minOf(x, .008f) - floor) * (rate * samples / SoftSpeech.SLICE).coerceAtMost(1f)
        if (excess <= .00004f) return 0f
        // 压缩动态范围：轻声可见，大声仍有余量。不要将麦克风增益再乘一次。
        return sqrt(excess / (excess + .007f))
    }
}

/** 只在界面线程保存最近几次电平。中间先动，两侧跟随刚才的声音，不生成模拟波形。 */
internal class CapsuleWave {
    private val peaks = floatArrayOf(.34f, .56f, .81f, .63f, 1f, .84f, .57f, .68f, .36f)
    private val delay = intArrayOf(64, 48, 16, 0, 0, 16, 32, 48, 64)
    private val attack = intArrayOf(38, 26, 21, 34, 18, 26, 40, 22, 32)
    private val release = intArrayOf(64, 78, 69, 98, 81, 93, 71, 80, 58)
    val bars = FloatArray(peaks.size)
    private val levels = FloatArray(8)
    private val times = LongArray(levels.size) { -1L }
    private var newest = 0
    private var previousMs = -1L

    fun reset() {
        bars.fill(0f)
        times.fill(-1L)
        levels.fill(0f)
        previousMs = -1L
    }

    private fun inputAt(now: Long, delayMs: Int): Float {
        // 中心立即响应。延迟线到达采样时刻时，下一帧才有可累计的上升时间。
        val time = if (delayMs == 0) now else now - delayMs - 1L
        var index = newest
        repeat(times.size) {
            val stamp = times[index]
            if (stamp < 0L || time - stamp > 110L) return 0f
            if (stamp <= time) return levels[index]
            index = if (index == 0) times.lastIndex else index - 1
        }
        return 0f
    }

    fun advance(now: Long, level: Float, sampledAt: Long): Boolean {
        val dt = if (previousMs < 0L) 16L else (now - previousMs).coerceAtLeast(0L)
        if (sampledAt > times[newest] && now - sampledAt in 0..110 && level.isFinite()) {
            newest = (newest + 1) % times.size
            times[newest] = sampledAt
            levels[newest] = level.coerceIn(0f, 1f)
        }
        var moving = false
        for (i in bars.indices) {
            val target = inputAt(now, delay[i]) * peaks[i]
            val tau = if (target > bars[i]) attack[i] else release[i]
            val next = target + (bars[i] - target) * exp(-dt.toFloat() / tau)
            bars[i] = if (next < .009f && target == 0f) 0f else next
            if (bars[i] > 0f) moving = true
        }
        previousMs = if (moving) now else -1L
        return moving
    }
}

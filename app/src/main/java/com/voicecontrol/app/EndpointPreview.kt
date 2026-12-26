package com.voicecontrol.app

import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask

/**
 * 2026-12-23 在等句尾的时间里先转写。这里没有动作入口，只有主检测器交出完整
 * 语音时才能取回文字。起点和全部采样必须相同，连末尾多一个采样也走原识别。
 * 只有收音线程能操作本对象；后台只做一次转写，不能与后续识别共用模型并发计算。
 */
internal class EndpointPreview<T : Any>(
    private val detector: Detector,
    private val decode: (FloatArray) -> T,
    private val allow: () -> Boolean,
) : AutoCloseable {
    companion object {
        // 比原来的 300 ms 早 4 个 512 采样窗。保持语音截取点一致，主路参数不变。
        const val WINDOW = 512
        const val GAP = .172f
        const val MAX_SAMPLES = 2 * 16000
        fun enabled(level: Int) = RecognitionSensitivity.minSilence(level) == .3f
    }

    data class Segment(val start: Int, val samples: FloatArray)

    interface Detector : AutoCloseable {
        fun accept(frame: FloatArray): Segment?
        fun reset()
    }

    private class Pending<T>(val start: Long, val samples: FloatArray, val job: FutureTask<T>)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "voice-endpoint") }
    private var cursor = 0L
    private var origin = 0L
    private var active = false
    private var failed = false
    private var pending: Pending<T>? = null
    var started = 0
        private set
    var reused = 0
        private set

    fun offer(frame: FloatArray, eligible: Boolean, mainReady: Boolean,
              input: EndpointInput? = null, speaking: () -> Boolean) {
        val at = cursor
        cursor += frame.size
        if (failed) return
        try {
            if (!eligible || frame.size != SoftSpeech.SLICE) {
                if (active) pause()
                return
            }
            if (!active) {
                // 从听写等模式回来时只取新的整窗，不把前一模式的声音带回来。
                if (at % WINDOW != 0L) return
                origin = at
                active = true
            }
            val segment = detector.accept(frame) ?: return
            if (pending != null || mainReady || segment.samples.size !in 1..MAX_SAMPLES ||
                !speaking() || !allow()) return
            val start = origin + segment.start
            // 必须先在收音线程拿回原声，后台任务不能去读下一帧正在更新的缓存。
            input?.original(start.toInt(), segment.samples)
            val task = FutureTask { decode(segment.samples) }
            val next = Pending(start, segment.samples, task)
            worker.execute(task)
            pending = next
            started++
        } catch (_: Exception) {
            // 提前检测是可选优化，失败时本会话沿用原路。
            failed = true
        }
    }

    /** 所有原解码入口之前先收回模型使用权。不能用 cancel 中断正在运行的 JNI 调用。 */
    fun finish(start: Int?, samples: FloatArray?): T? {
        val item = pending ?: return null
        pending = null
        var interrupted = false
        try {
            while (true) {
                try {
                    val text = item.job.get()
                    if (failed || !active || start == null || item.start != start.toLong() ||
                        samples == null || !item.samples.contentEquals(samples)) return null
                    reused++
                    return text
                } catch (_: InterruptedException) {
                    interrupted = true
                } catch (_: ExecutionException) {
                    failed = true
                    return null
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun pause() {
        active = false
        finish(null, null)
        detector.reset()
    }

    fun reset() {
        cursor = 0
        if (active) runCatching { pause() }.onFailure { failed = true }
    }

    override fun close() {
        finish(null, null)
        worker.shutdown()
        runCatching { detector.close() }
    }
}

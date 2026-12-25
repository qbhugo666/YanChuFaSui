package com.voicecontrol.app

import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 开关只随用户操作改变。关掉再打开也不能让旧缓存重新获得保存资格。 */
internal class TestAudioChoice(initial: Boolean, private val persist: (Boolean) -> Unit) {
    @Volatile var token: Any? = if (initial) Any() else null
        private set

    fun change(enabled: Boolean) {
        if (enabled == (token != null)) return
        token = if (enabled) Any() else null
        persist(enabled)
    }
}

/**
 * 只有单线程 io 可以碰 WAV。这里没有修改用户开关的入口。
 * 2026-12-21 设备曾在提示被系统拦截后丢失开关，保存异常只改变本次写入状态。
 */
internal class TestAudioSink(
    private val io: Executor,
    private val open: () -> WavJournal,
    private val clock: () -> Long,
    private val report: (Issue) -> Unit
) {
    enum class Issue { BUSY, SAVE_FAILED, SPACE }
    private val queued = AtomicInteger()
    private val dropping = AtomicBoolean()
    private var writer: WavJournal? = null
    private var owner: Any? = null
    private var retryAt = 0L
    private var lastIssue: Issue? = null
    private var lastReport = 0L

    private fun warn(issue: Issue) {
        val now = clock()
        if (lastIssue == issue && now - lastReport < 30_000L) return
        lastIssue = issue
        lastReport = now
        runCatching { report(issue) }
    }

    private fun seal() {
        val old = writer ?: return
        writer = null
        try { old.close() } catch (_: Exception) { warn(Issue.SAVE_FAILED) }
    }

    // 退出或切换录音器时先排完旧数据。迟到的关闭不能截断新会话。
    fun finish(source: Any) = io.execute { if (owner === source) seal() }

    /** 切换开关后，旧采样由调用方的代次校验丢弃。 */
    fun reset() = io.execute {
        seal()
        owner = null
        retryAt = 0L
    }

    /** media 在写入前核对页面和录音环境，null 表示本段不允许保存。 */
    fun submit(source: Any, block: ByteBuffer, start: Long, level: Int, media: () -> Boolean?) {
        val data = block.array()
        if (queued.incrementAndGet() > 10) {
            queued.decrementAndGet()
            data.fill(0)
            // 只排一次分段操作。绝不阻塞麦克风，也不把丢失前后的声音拼在一起。
            if (dropping.compareAndSet(false,true)) io.execute {
                seal()
                warn(Issue.BUSY)
                dropping.set(false)
            }
            return
        }
        io.execute {
            try {
                if (source !== owner) {
                    seal()
                    owner = source
                    retryAt = 0L
                }
                if (clock() < retryAt) return@execute
                val playing = media()
                if (playing == null) {
                    writer?.close()
                    return@execute
                }
                val out = writer ?: open().also { writer = it }
                if (!out.append(data,block.position(),start,level,playing)) {
                    seal()
                    // 达到上限不覆盖旧数据。下次聆听重查，期间腾出空间也可以继续。
                    retryAt = clock() + 60_000L
                    warn(Issue.SPACE)
                }
            } catch (_: Exception) {
                seal()
                retryAt = clock() + 3_000L
                warn(Issue.SAVE_FAILED)
            } finally {
                data.fill(0)
                queued.decrementAndGet()
            }
        }
    }
}

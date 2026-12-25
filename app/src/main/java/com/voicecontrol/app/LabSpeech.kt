package com.voicecontrol.app

import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 一句一个连接。调用方负责采集和判停，本类不接触麦克风、文件、日志或界面。 */
internal class LabSpeech internal constructor(
    key: String,
    private val onFinal: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val allowSend: () -> Boolean,
    private val factory: () -> WebSocket.Factory,
    private val resultTimeoutMs: Long
) {
    constructor(
        key: String,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
        allowSend: () -> Boolean = { true }
    ) : this(key, onFinal, onError, allowSend, { client }, 4_000L)

    private companion object {
        const val LIMIT = 12 * 16_000
        const val TIMEOUT = "云端识别超时"
        const val FAILED = "云端识别不可用"
        const val EMPTY = "没有听清，请再说一次"
        // 计时不排在取密钥、握手或压缩之后。只在使用云端语音时启动，空闲后释放线程。
        val clock by lazy {
            ScheduledThreadPoolExecutor(1) { r ->
                Thread(r, "LabSpeechTimeout").apply { isDaemon = true }
            }.apply {
                removeOnCancelPolicy = true
                setKeepAliveTime(20, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
            }
        }
        val client by lazy {
            OkHttpClient.Builder()
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .connectTimeout(4, TimeUnit.SECONDS).writeTimeout(4, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS).build()
        }
    }

    private val worker = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "LabSpeech").apply { isDaemon = true }
    }.apply { setExecuteExistingDelayedTasksAfterShutdownPolicy(false) }

    // 录音线程仅复制已有样本，绝不等待网络或编码。固定上限 384 KB，终止时清零。
    private val pcm = ShortArray(LIMIT)
    private var received = 0
    private var started = false
    private var ending = false
    private val deadlines = ArrayList<ScheduledFuture<*>>(3)
    @Volatile private var stopped = false
    @Volatile private var initialized = false
    @Volatile private var apiKey: String? = key
    @Volatile private var socket: WebSocket? = null

    // 以下状态只由同一个后台线程读写。
    private var sent = 0
    private var sequence = 2
    private var pacing = false
    private var sentLast = false

    @Synchronized fun start(provideKey: (() -> String?)? = null) {
        if (started || stopped) return
        started = true
        deadline(5_000) { !initialized }
        deadline(17_000)
        post {
            if (!allowed()) return@post
            val key = if (provideKey != null) provideKey() else apiKey
            apiKey = null
            if (stopped) return@post
            if (key.isNullOrEmpty()) {
                stop(error = "请检查豆包语音密钥")
                return@post
            }
            val request = LabSpeechProtocol.request(key)
            val factory = factory()
            if (!allowed()) return@post
            val opening = factory.newWebSocket(request, listener)
            synchronized(this) {
                if (!stopped) socket = opening
            }
            if (stopped) opening.cancel()
        }
        if (ending) finishPending()
    }

    @Synchronized fun offer(pcm: ShortArray, size: Int) {
        // 2026-12-20 会话发布和 start 之间、密钥读取期间都要保留授权后的开头，不能丢掉“不要”。
        if (stopped || ending || size == 0) return
        if (size < 0 || size > pcm.size || size > LIMIT - received) {
            ending = true
            post { stop(error = "这句话太长，请分开说") }
            return
        }
        pcm.copyInto(this.pcm, received, 0, size)
        val before = received
        received += size
        if (started && (received - 1) / 1600 != (before - 1) / 1600) post { pump() }
    }

    @Synchronized fun finish() {
        if (stopped || ending) return
        ending = true
        if (started) finishPending()
    }

    private fun finishPending() {
        deadline(resultTimeoutMs)
        post { if (received == 0) stop(error = EMPTY) else pump() }
    }

    fun cancel() = stop()

    // 只从同步的 start / finish 注册，取消和所有终态共用 stop 的一次性关口。
    private fun deadline(ms: Long, expired: () -> Boolean = { true }) {
        deadlines.add(clock.schedule(Runnable { if (expired()) stop(error = TIMEOUT) }, ms, TimeUnit.MILLISECONDS))
    }

    private fun post(delayMs: Long = 0, action: () -> Unit) {
        if (stopped) return
        try {
            worker.schedule({
                if (!stopped) try {
                    action()
                } catch (_: Exception) {
                    stop(error = FAILED)
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            // cancel 与 WebSocket 回调并发时，已结束的会话不再投递。
        }
    }

    private fun allowed(): Boolean {
        if (stopped) return false
        if (!allowSend()) {
            stop(error = "云端识别已停止")
            return false
        }
        return !stopped
    }

    private fun send(frame: ByteString): Boolean {
        if (!allowed()) return false
        // OkHttp.send 只把帧放入发送队列。与 stop 串行，防止检查权限后到入队之间被取消。
        val queued = synchronized(this) { !stopped && socket?.send(frame) == true }
        if (queued) return true
        stop(error = FAILED)
        return false
    }

    // 等服务端确认首包再发音频。积压时按 200ms 追赶，常态按 100ms 发送。
    // 保留至少一个真实采样给负序号的尾包，避免恰好整帧时发送空包。
    private fun pump() {
        if (!initialized || pacing || sentLast || stopped) return
        val (available, end) = synchronized(this) { (received - sent) to ending }
        if (available <= 0 || !end && available <= 1600) return
        val last = end && available <= 3200
        val count = when {
            last -> available
            available > 3200 -> 3200
            else -> 1600
        }
        if (!send(LabSpeechProtocol.audio(sequence++, pcm, sent, count, last))) return
        pcm.fill(0, sent, sent + count)
        sent += count
        sentLast = last
        if (!last) {
            pacing = true
            post(100) { pacing = false; pump() }
        }
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = post {
            send(LabSpeechProtocol.initFrame())
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (bytes.size > LabSpeechProtocol.MAX_RESPONSE) {
                post { stop(error = FAILED) }
                return
            }
            post {
                val final = LabSpeechProtocol.result(bytes)
                if (final != null) {
                    if (!sentLast) stop(error = FAILED)
                    else if (final.isBlank()) stop(error = EMPTY)
                    else if (allowed()) stop(text = final)
                } else if (!initialized) {
                    initialized = true
                    pump()
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) = post { stop(error = FAILED) }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = post { stop(error = FAILED) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = post { stop(error = FAILED) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val error = when (response?.code) {
                401, 403 -> "请检查豆包语音密钥和服务权限"
                429 -> "云端识别请求过多，请稍后重试"
                else -> FAILED
            }
            post { stop(error = error) }
        }
    }

    private fun stop(text: String? = null, error: String? = null) {
        val closing = synchronized(this) {
            if (stopped) return
            stopped = true
            apiKey = null
            deadlines.forEach { it.cancel(false) }
            deadlines.clear()
            socket.also { socket = null }
        }
        worker.shutdown()
        pcm.fill(0)
        // 已经得到最终结果时，即使底层连接恰好断开也要回调，不能吞掉整句话。
        if (closing != null) {
            val closed = text != null && runCatching { closing.close(1000, null) }.getOrDefault(false)
            if (!closed) runCatching { closing.cancel() }
        }
        if (text != null) onFinal(text) else if (error != null) onError(error)
    }
}

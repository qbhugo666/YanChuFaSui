package com.voicecontrol.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import java.lang.ref.WeakReference

/**
 * 开关表示允许使用服务，助手状态只属于这次聆听。点击设置入口时先在进程内
 * 留一次请求，不能只靠一个外部 Intent 进入。已有会话复用原麦克风和截止时间。
 */
internal object LabAssistantSession {
    private var requestedUntil = 0L
    private val listeners = mutableSetOf<() -> Unit>()
    @Volatile private var owner = WeakReference<LabRuntime>(null)
    val current get() = owner.get()
    val active get() = current != null
    @Volatile var revision = 0L
        private set

    fun observe(listener: () -> Unit) { listeners.add(listener) }
    fun remove(listener: () -> Unit) { listeners.remove(listener) }
    fun enter(context: Context): Boolean {
        if (!LabSettings.aiEnabled(context)) return false
        if (active) return true
        requestedUntil = SystemClock.elapsedRealtime() + 15_000L
        return runCatching {
            val intent = Intent(context,VoiceService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) != null
            else context.startService(intent) != null
        }.getOrDefault(false).also { if (!it) clearRequest() }
    }

    fun clearRequest() { requestedUntil = 0L }
    fun consumeRequest(): Boolean {
        val until = requestedUntil
        clearRequest()
        return SystemClock.elapsedRealtime() < until
    }
    fun attach(runtime: LabRuntime) {
        if (current === runtime) return
        current?.cancel()
        owner = WeakReference(runtime)
        changed()
    }
    fun detach(runtime: LabRuntime) {
        if (current !== runtime) return
        owner.clear()
        changed()
    }
    fun leave() {
        clearRequest()
        current?.leave()
    }
    private fun changed() {
        revision++
        listeners.toList().forEach { it() }
    }
}

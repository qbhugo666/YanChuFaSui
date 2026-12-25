package com.voicecontrol.app

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.voicecontrol.app.LabNavigator.Screen

/** 导航决策与设备分开。回归测试直接驱动 LabTask，只替换时钟、手机和模型。 */
internal interface LabNavigationDevice {
    data class Launch(val target: String?, val component: String = "", val onlyOpen: Boolean = false)
    val memory: LabMemory
    fun now(): Long
    fun post(delay: Long, job: () -> Unit)
    fun cancel()
    fun active(): Boolean
    fun page(): Any?
    fun message(text: String, question: Boolean = false)
    fun prepare(goal: String): Launch
    fun openNamedApp(goal: String): Boolean
    fun foregroundPackage(): String?
    fun snapshot(): Screen?
    fun click(screen: Screen, id: Int, live: () -> Boolean): Boolean
    fun scroll(screen: Screen, live: () -> Boolean): Boolean
    fun back(screen: Screen, live: () -> Boolean): Boolean
    fun ask(goal: String, screen: Screen, path: List<String>, live: () -> Boolean): LabModel.Answer<LabPolicy.Plan>
}

internal class LabNavigationPhone(private val service: VoiceControlService, explicit: String?) : LabNavigationDevice {
    override val memory = LabMemory(service)
    private val handler = Handler(Looper.getMainLooper())
    private val nav = LabNavigator(service, searchLists = LabNavigatorRules.settingsItem(explicit),
        recoverNavigation = explicit != null)
    private val profile = LabSettings.profile(service)
    @Volatile private var model: LabModel? = null
    @Volatile private var canceled = false

    override fun now() = SystemClock.elapsedRealtime()
    override fun post(delay: Long, job: () -> Unit) { handler.postDelayed(job,delay) }
    override fun cancel() {
        canceled = true
        handler.removeCallbacksAndMessages(null)
        model?.cancel()
    }
    override fun active() = !canceled && VoiceControlService.labService() === service && LabSettings.aiEnabled(service)
    override fun page() = VoiceControlService.motionPage()
    override fun message(text: String, question: Boolean) { VoiceControlService.assistantMessage(text,question = question) }

    override fun prepare(goal: String) =
        LabNavigationDevice.Launch(nav.launchPackage(goal),nav.launchComponent().orEmpty(),nav.onlyOpen())
    override fun openNamedApp(goal: String) = nav.openNamedApp(goal)
    override fun foregroundPackage() = nav.foregroundPackage()
    override fun snapshot() = nav.snapshot()
    override fun click(screen: Screen, id: Int, live: () -> Boolean) = nav.click(screen,id,live).also(::moved)
    override fun scroll(screen: Screen, live: () -> Boolean) = nav.scroll(screen,live).also(::moved)
    override fun back(screen: Screen, live: () -> Boolean) = nav.back(screen,live).also(::moved)
    private fun moved(sent: Boolean) { if (sent) service.shortcutGestureFinished() }

    override fun ask(goal: String, screen: Screen, path: List<String>, live: () -> Boolean): LabModel.Answer<LabPolicy.Plan> {
        // 只有真正需要规划时才解密。本地命中的任务不读取密钥，也不建立网络请求。
        val secret = runCatching { LabSettings.aiKey(service,profile) }.getOrNull()
        if (secret.isNullOrBlank()) return LabModel.Answer(error = "请重新设置 AI 密钥")
        val client = LabModel.phone(service,profile).also { model = it }
        return client.ask(secret,goal,screen,path) { !canceled && live() }
    }
}

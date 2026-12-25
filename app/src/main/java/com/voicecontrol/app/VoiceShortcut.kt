package com.voicecontrol.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

internal sealed class ShortcutStep {
    data class Tap(val label: String, val owner: String = "", val navigation: Boolean = false) : ShortcutStep() {
        fun safeNavigation() = navigation && LabNavigatorRules.allowedPackage(owner) &&
            label != "图标" && LabNavigatorRules.label(label) == label

        fun navigationTarget(screen: LabNavigator.Screen): LabNavigator.Target? {
            if (!safeNavigation() || screen.packageName != owner) return null
            return screen.targets.singleOrNull { it.label == label }
        }
    }
    data class Drag(val x: Int, val y: Int, val endX: Int, val endY: Int,
                    val width: Int, val height: Int, val anchor: String, val owner: String = "") : ShortcutStep() {
        fun valid() = width > 1 && height > 1 && x in 0 until width && endX in 0 until width &&
            y in 0 until height && endY in 0 until height && (x != endX || y != endY) && anchor.isNotBlank()
    }
    data class ButtonAt(val owner: String, val id: String, val kind: String, val x: Int, val y: Int,
                        val width: Int, val height: Int) : ShortcutStep()
    enum class SystemAction(val command: String, val label: String) {
        HOME("go_home", "回到桌面"), BACK("go_back", "返回"), NOTIFICATIONS("show_notifications", "打开通知中心"),
        CONTROLS("show_quick_settings", "打开控制中心"), RECENTS("open_recents", "打开最近任务")
    }
    data class System(val action: SystemAction, val owner: String = "") : ShortcutStep()
    data class OpenApp(val component: String, val label: String, val source: StepTarget? = null) : ShortcutStep()
    data class Swipe(val command: String, val owner: String) : ShortcutStep()
    data class PullShade(val right: Boolean) : ShortcutStep()
    data class Captured(val data: RecordedAction) : ShortcutStep()
    data class Checked(val action: ShortcutStep, val after: StepPage) : ShortcutStep()
    fun action(): ShortcutStep = if (this is Checked) action else this
    fun ownerOr(fallback: String?): String? = when (this) {
        is Captured -> data.target.page.owner
        is Checked -> action.ownerOr(fallback)
        is Tap -> owner.ifEmpty { fallback }
        is Drag -> owner.ifEmpty { fallback }
        is ButtonAt -> owner
        is Swipe -> owner
        is System -> owner.ifEmpty { null }
        is OpenApp, is PullShade -> null
    }
    fun title(): String = when (this) {
        is Captured -> data.title()
        is Checked -> action.title()
        is System -> action.label
        is PullShade -> if (right) "从右上角下拉" else "从左上角下拉"
        is OpenApp -> "打开「$label」"
        is ButtonAt -> "点击${listOf("上", "中", "下")[(y.toLong() * 3 / height).toInt().coerceIn(0, 2)]}方${listOf("左侧", "中间", "右侧")[(x.toLong() * 3 / width).toInt().coerceIn(0, 2)]}的图标"
        is Swipe -> swipeNames.getValue(command)
        is Tap -> "点击「$label」"
        is Drag -> if (kotlin.math.abs(endX - x) > kotlin.math.abs(endY - y))
            (if (endX > x) "向右拖动" else "向左拖动") else (if (endY > y) "向下拖动" else "向上拖动")
    }
    companion object {
        fun edgePull(x: Int, y: Int, toX: Int, toY: Int, width: Int, height: Int, edge: Int): PullShade? {
            if (width <= 0 || height <= 0 || x !in 0 until width || y !in 0..edge ||
                toY - y < height / 8 || toY - y < kotlin.math.abs(toX - x) * 2) return null
            return PullShade(x >= width / 2)
        }
        val swipeNames = mapOf("swipe_left" to "向左滑动", "swipe_right" to "向右滑动",
            "swipe_up" to "向上滑动", "swipe_down" to "向下滑动")
    }
}

internal data class VoiceShortcut(val name: String, val app: String, val component: String,
                                 val steps: List<ShortcutStep> = emptyList(), val autoStart: Boolean = false) {
    fun withStart(app: String, component: String): VoiceShortcut {
        val previous = this.component.substringBefore('/', "")
        val bound = if (previous.isBlank()) steps else steps.map { step ->
            val action = step.action()
            val rebound = when {
                action is ShortcutStep.Tap && action.owner.isEmpty() -> action.copy(owner = previous)
                action is ShortcutStep.Drag && action.owner.isEmpty() -> action.copy(owner = previous)
                else -> action
            }
            if (step is ShortcutStep.Checked) step.copy(action = rebound) else rebound
        }
        return copy(app = app, component = component, steps = bound, autoStart = false)
    }

    fun encode(): String {
        val items = JSONArray()
        for (step in steps) {
            val s = step.action()
            val item = when (s) {
                is ShortcutStep.Captured -> JSONArray().put("recorded").put(s.data.json())
                is ShortcutStep.Checked -> error("嵌套页面条件")
                // 2026-12-20 新类型让旧版本拒绝未知导航步骤，避免降级为普通文字点击。
                is ShortcutStep.Tap -> JSONArray().put(if (s.navigation) "navigation" else "tap").put(s.label).put(s.owner)
                is ShortcutStep.Drag -> JSONArray().put("drag").put(s.x).put(s.y).put(s.endX).put(s.endY)
                    .put(s.width).put(s.height).put(s.anchor).put(s.owner)
                is ShortcutStep.System -> JSONArray().put("system").put(s.action.name).also { if (s.owner.isNotEmpty()) it.put(s.owner) }
                is ShortcutStep.PullShade -> JSONArray().put("shade").put(s.right)
                is ShortcutStep.Swipe -> JSONArray().put("swipe").put(s.command).put(s.owner)
                is ShortcutStep.OpenApp -> JSONArray().put("launch").put(s.component).put(s.label).also { row ->
                    s.source?.let { row.put(it.json()) }
                }
                is ShortcutStep.ButtonAt -> JSONArray().put("button").put(s.owner).put(s.id).put(s.kind)
                    .put(s.x).put(s.y).put(s.width).put(s.height)
            }
            items.put(if (step is ShortcutStep.Checked) JSONObject().put("action", item).put("waitAfter", step.after.json()) else item)
        }
        return JSONObject().put("schemaVersion", 2).put("name", name).put("app", app).put("component", component)
            .put("autoStart", autoStart).put("steps", items).toString()
    }

    companion object {
        const val HOME = "@home"
        const val LIMIT = 24
        fun validName(value: String) = value.length in 1..24 && value.all { it.isLetterOrDigit() } &&
            !value.contains("退出")
        fun decode(raw: String?, draft: Boolean = false): VoiceShortcut? = runCatching {
            val o = JSONObject(raw ?: return null)
            require(o.optInt("schemaVersion", 1) in 1..2)
            val items = o.getJSONArray("steps")
            require(items.length() <= LIMIT)
            val steps = (0 until items.length()).map { i ->
                val wrapper = items.optJSONObject(i)
                val a = wrapper?.getJSONArray("action") ?: items.getJSONArray(i)
                val step = when (a.getString(0)) {
                    "recorded" -> ShortcutStep.Captured(RecordedAction.read(a.getJSONObject(1)))
                    "tap" -> ShortcutStep.Tap(a.getString(1).also { require(it.isNotBlank() && it.length <= 80) }, a.optString(2))
                    "navigation" -> ShortcutStep.Tap(a.getString(1), a.getString(2), navigation = true)
                        .also { require(it.safeNavigation()) }
                    "drag" -> ShortcutStep.Drag(a.getInt(1), a.getInt(2), a.getInt(3), a.getInt(4),
                        a.getInt(5), a.getInt(6), a.getString(7), a.optString(8)).also { require(it.valid()) }
                    "system" -> ShortcutStep.System(ShortcutStep.SystemAction.valueOf(a.getString(1)), a.optString(2))
                    "shade" -> ShortcutStep.PullShade(a.getBoolean(1))
                    "swipe" -> ShortcutStep.Swipe(a.getString(1), a.getString(2)).also {
                        require(it.command in ShortcutStep.swipeNames && it.owner.isNotBlank())
                    }
                    "launch" -> ShortcutStep.OpenApp(a.getString(1), a.getString(2), a.optJSONObject(3)?.let(StepTarget::read)).also {
                        require(it.component.contains('/') && it.label.isNotBlank()) }
                    "button" -> ShortcutStep.ButtonAt(a.getString(1), a.getString(2), a.getString(3),
                        a.getInt(4), a.getInt(5), a.getInt(6), a.getInt(7)).also {
                        require(it.owner.isNotBlank() && it.kind.isNotBlank() && it.x in 0 until it.width && it.y in 0 until it.height)
                    }
                    else -> error("未知步骤")
                }
                if (wrapper == null) step else ShortcutStep.Checked(step, StepPage.read(wrapper.getJSONArray("waitAfter")))
            }
            VoiceShortcut(o.getString("name"), o.getString("app"), o.getString("component"), steps, o.optBoolean("autoStart", false))
                .also { require((validName(it.name) || (draft && it.name.isEmpty())) && (it.component.isEmpty() || it.component == HOME || it.component.contains('/'))) }
        }.getOrNull()
    }
}

internal class ShortcutStore(private val prefs: SharedPreferences, private val commands: () -> Set<String>) {
    constructor(context: Context) : this(context.getSharedPreferences("voice_shortcuts", Context.MODE_PRIVATE),
        reservedNames(context))

    companion object {
        private fun reservedNames(context: Context): () -> Set<String> {
            val builtIn by lazy {
                val json = context.assets.open("commands.json").bufferedReader().use { it.readText() }
                CommandMatcher.fromJson(json).hotwords().toSet()
            }
            return { builtIn + CustomBindings.all(context).map { it.phrase } }
        }
    }
    var draft: VoiceShortcut?
        get() = VoiceShortcut.decode(prefs.getString("draft", null), draft = true)
        set(value) { prefs.edit().putString("draft", value?.encode()).apply() }
    fun get(name: String) = VoiceShortcut.decode(prefs.getString("saved:$name", null))
    fun names() = prefs.all.keys.filter { it.startsWith("saved:") }.map { it.removePrefix("saved:") }.sorted()
    fun save(value: VoiceShortcut) {
        prefs.edit().putString("saved:${value.name}", value.encode()).remove("draft").apply()
    }
    // 新建助手路径与手录编辑器共用清单，不接管、不删除尚未完成的手录草稿。
    fun saveNavigation(value: VoiceShortcut): String? = synchronized(prefs) {
        nameError(value.name)?.let { return it }
        // 旧版的两个入口词仍是保留名称，避免存量快捷操作在版本间发生冲突。
        if (LabPolicy.request(value.name) != null || LabPolicy.stop(value.name) ||
            value.name == "云端听写" || value.name == "云端指令")
            return "这个说法已是操作口令，请换个名字"
        if (draft?.name == value.name) return "已有同名草稿，请换个口令"
        val owner = (value.steps.firstOrNull() as? ShortcutStep.Tap)?.owner
        if (owner == null || value.steps.size > VoiceShortcut.LIMIT ||
            value.steps.any { it !is ShortcutStep.Tap || !it.safeNavigation() || it.owner != owner } ||
            value.component.isNotEmpty() && (value.component.substringBefore('/', "") != owner ||
                value.component.substringAfter('/').isBlank())) return "这条路径不能保存"
        prefs.edit().putString("saved:${value.name}", value.encode()).apply()
        null
    }
    fun nameError(name: String, old: String? = null): String? = ShortcutWords.nameError(name, old,
        { prefs.contains("saved:$it") }, commands())
    fun rename(old: String, name: String): String? {
        val saved = get(old) ?: return "这条快捷操作已不存在"
        nameError(name, old)?.let { return it }
        if (name == old) return null
        val edit = prefs.edit().remove("saved:$old").putString("saved:$name", saved.copy(name = name).encode())
        draft?.takeIf { it.name == old }?.let { edit.putString("draft", it.copy(name = name).encode()) }
        edit.apply()
        return null
    }
    fun remove(name: String) { prefs.edit().remove("saved:$name").apply() }
}

/** One step owns one gesture. Wait through layout changes, then accept one dispatch only. */
internal class ShortcutStepGate(start: Long) {
    private val deadline = start + 15_000L
    private var last: Pair<Int, Int>? = null
    private var lastScreen: LabNavigator.Screen? = null
    private var sent = false
    enum class Decision { WAIT, READY, IN_FLIGHT, TIMEOUT }

    fun observe(target: Pair<Int, Int>?, now: Long, screen: LabNavigator.Screen? = null): Decision {
        if (now >= deadline) return Decision.TIMEOUT
        if (sent) return Decision.IN_FLIGHT
        // 同一位置的按钮可能来自另一页。助手路径还要连续两次看到一致的页面。
        val stable = target != null && target == last && screen == lastScreen
        last = target
        lastScreen = if (target != null) screen else null
        return if (stable) Decision.READY else Decision.WAIT
    }
    fun delayForCompletion(now: Long) = (deadline - now).coerceAtLeast(1)
    fun dispatched() { sent = true }
    fun invalidate() { last = null; lastScreen = null }
}

/** A single launcher animation may report several scroll updates for one page turn. */
internal class DemoHomeSwipe {
    private var lastTime = -1L
    private var lastDirection = 0
    private var distance = 0L
    private var recorded = false
    private var ignoreUntil = -1L
    private var ignoreDirection = 0

    fun reset() {
        lastTime = -1L
        lastDirection = 0
        distance = 0
        recorded = false
        ignoreUntil = -1L
        ignoreDirection = 0
    }

    fun ignoreThrough(time: Long, direction: Int) {
        reset()
        ignoreUntil = time
        ignoreDirection = direction
    }

    fun observe(dx: Int, dy: Int, time: Long, slop: Int): String? {
        val travel = kotlin.math.abs(dx.toLong())
        val direction = dx.compareTo(0)
        if (travel <= kotlin.math.abs(dy.toLong())) return null
        if (time <= ignoreUntil && direction == ignoreDirection) return null
        if (time - lastTime !in 0..300 || direction != lastDirection) {
            distance = 0
            recorded = false
        }
        lastTime = time
        lastDirection = direction
        distance += travel
        if (recorded || distance <= slop) return null
        recorded = true
        return if (direction > 0) "swipe_left" else "swipe_right"
    }
}

internal class DemonstratedTap(val label: String, val x: Int, val y: Int, val time: Long) {
    fun isReceipt(eventTime: Long, overlaps: Boolean?, eventLabel: String?): Boolean =
        eventTime - time in -80L..700L && (overlaps == true || (overlaps == null && label == eventLabel))
}

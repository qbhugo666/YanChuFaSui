package com.voicecontrol.app

import android.content.SharedPreferences
import com.voicecontrol.app.LabNavigator.Screen
import com.voicecontrol.app.LabNavigator.Target
import org.json.JSONArray

/**
 * 每条经验只回答「在这个应用的这一页，要找指定目标，走哪个入口」。
 * 2026-12-25：翻页或返回不能保存为整段快捷操作，但不应丢掉已核实的菜单关系。
 * 与主动教学共用已排除备份的私有文件，单独限额。不进入对话、模型工具或快捷操作。
 */
internal class LabMenuMemory(private val data: SharedPreferences) {
    companion object {
        const val KEY = "@menu-steps-v1"
        const val MAX = 64
        private val packageName = Regex("""[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)+""")
    }

    data class Entry(val app: String, val goal: String, val page: String, val via: String) {
        fun sameSlot(other: Entry) = app == other.app && page == other.page && LabPolicy.equivalent(goal,other.goal)
        fun valid() = app.length in 3..180 && packageName.matches(app) && LabNavigatorRules.allowedPackage(app) &&
            LabNavigatorRules.label(goal) == goal && LabNavigatorRules.label(page) == page &&
            LabNavigatorRules.label(via) == via && !LabPolicy.equivalent(page,via) &&
            !LabPolicy.equivalent(goal,page) && !LabPolicy.equivalent(goal,via)
    }

    fun entries(): List<Entry> = runCatching {
        val raw = data.getString(KEY,null) ?: return emptyList()
        if (raw.length > 32_768) return emptyList()
        val rows = JSONArray(raw)
        if (rows.length() > MAX) return emptyList()
        List(rows.length()) { i ->
            val row = rows.getJSONArray(i)
            require(row.length() == 4)
            Entry(row.getString(0),row.getString(1),row.getString(2),row.getString(3))
        }.filter { it.valid() }
    }.getOrDefault(emptyList())

    private fun write(rows: List<Entry>) {
        val editor = data.edit()
        if (rows.isEmpty()) editor.remove(KEY) else {
            val json = JSONArray()
            for (e in rows) json.put(JSONArray().put(e.app).put(e.goal).put(e.page).put(e.via))
            editor.putString(KEY,json.toString())
        }
        editor.apply()
    }

    fun forget(entry: Entry) {
        val old = entries()
        if (entry in old) write(old - entry)
    }

    fun forgetGoal(name: String): String {
        val all = entries()
        val selected = all.filter { LabPolicy.equivalent(it.goal,name) }
        if (selected.isEmpty()) return "未找到这条记忆"
        if (selected.any { it.app != selected.first().app }) return "多个应用有这条路线\n请在「记忆与用量」中选择"
        write(all - selected.toSet())
        return "已忘记「$name」的路线"
    }

    fun remember(verified: List<Entry>) {
        if (verified.isEmpty() || verified.size > 6 || !verified.all { it.valid() }) return
        val old = entries()
        val rows = old.toMutableList()
        for (step in verified) {
            if (rows.any { it.sameSlot(step) && it.via == step.via }) continue
            rows.removeAll(step::sameSlot)
            rows.add(step)
        }
        if (rows != old) write(rows.takeLast(MAX))
    }
}

/** 未完成的尝试只在当前任务暂存。派发成功、模型说完成、滚动和返回都不能证明走对了。 */
internal class LabMenuJourney(
    private val memory: LabMenuMemory,
    private val app: String,
    val goal: String
) {
    private val cache = memory.entries().filter { it.app == app && LabPolicy.equivalent(it.goal,goal) }
    private val verified = mutableListOf<LabMenuMemory.Entry>()
    private var pending: LabMenuMemory.Entry? = null
    private val visited = mutableSetOf<String>()

    fun eligible(screen: Screen) = screen.packageName == app && !screen.hasDraft &&
        (!screen.editorOpen || app == "com.android.settings" && screen.title != null)

    // 只记对应菜单名。编号和坐标完全取自眼前这一页，重名、遮挡与编辑中的页面不套用。
    fun next(screen: Screen): Target? {
        if (!eligible(screen) || screen.title in visited ||
            screen.unavailable.any { LabPolicy.equivalent(goal,it) }) return null
        val hint = cache.singleOrNull { it.page == screen.title } ?: return null
        if (hint.via in visited) return null
        return offered(screen,hint.via)
    }

    private fun offered(screen: Screen, name: String): Target? {
        if (screen.unavailable.any { LabPolicy.equivalent(name,it) }) return null
        val button = screen.targets.singleOrNull { LabPolicy.equivalent(name,it.label) } ?: return null
        return button.takeIf { it.label == name && screen.uniqueTarget(it.id) == it }
    }

    fun canFinishManually(screen: Screen) = eligible(screen) && screen.title != null &&
        verified.lastOrNull()?.let { LabPolicy.equivalent(screen.title,it.via) } == true

    // 本人点选必须是刚才给出的具体选项，而且新页标题要与那个唯一入口一致。
    fun manualChoice(before: Screen, after: Screen, choices: List<Target>): Target? {
        if (!eligible(before) || !eligible(after) || before.title == after.title ||
            LabPolicy.equivalent(after.title,goal)) return null
        return choices.singleOrNull { LabPolicy.equivalent(after.title,it.label) && offered(before,it.label) == it }
    }

    fun selected(screen: Screen, target: Target) {
        val from = screen.title
        pending = if (from != null && eligible(screen) && visited.add(from) && offered(screen,target.label) == target)
            LabMenuMemory.Entry(app,goal,from,target.label).takeIf { it.valid() } else null
    }

    fun arrived(screen: Screen) {
        val step = pending
        pending = null
        if (!eligible(screen)) { verified.clear(); return }
        if (step != null) {
            if (LabPolicy.equivalent(screen.title,step.via) && screen.title !in visited) verified.add(step)
            else {
                // 确认去了别处就废弃旧提示。不能把意外跳转前的一段拼到补救路线里。
                verified.clear()
                if (screen.title != null && screen.title != step.page)
                    cache.singleOrNull { it.sameSlot(step) && it.via == step.via }?.let(memory::forget)
            }
        }
        if (LabPolicy.equivalent(screen.title,goal)) memory.remember(verified)
    }

    fun back() { pending = null; verified.clear() }
}

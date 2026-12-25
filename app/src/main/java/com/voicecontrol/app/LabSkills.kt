package com.voicecontrol.app

import android.content.Context
import android.os.SystemClock
import com.voicecontrol.app.LabTools.Call
import com.voicecontrol.app.LabMemory.Companion.Teaching

/** 学到什么由手机执行器报告。不能把模型自称的「已完成」存成操作。 */
internal class LabSkills(private val memory: LabMemory, private val shortcuts: ShortcutStore,
                         private val now: () -> Long) {
    constructor(context: Context) : this(LabMemory(context),ShortcutStore(context),SystemClock::elapsedRealtime)
    private var example: LabMemory.Item? = null
    private var validUntil = 0L
    fun reset() { example = null; validUntil = 0 }
    // 只在本次助手会话里复用确实生效的说法。不给新页面重放点击、编号、位置或上下文指代。
    private val recent = linkedMapOf<String,Call>()
    fun endSession() { reset(); recent.clear() }
    fun learned(words: String) = memory.recall(words) ?: recent[words]
    fun local(words: String) = learned(words) ?: LabTools.local(words) ?: memory.opening(words)
    fun verified(words: String, call: Call, before: Int, after: Int?) {
        if (after == null || before == after || !LabMemory.allowedPhrase(words) ||
            LabTools.gate(words,call) != LabTools.Gate.RUN || LabTools.local(words) != null) return
        val changed = when (call.action) {
            "volume_up","show_labels","show_grid" -> after > before
            "volume_down" -> after < before
            else -> false
        }
        if (!changed || listOf("它","那个","这个","刚才","这里","这边","那里","继续","再来").any(words::contains)) return
        if (recent.size >= 16) recent.remove(recent.keys.first())
        recent[words] = call
    }
    fun observed(phrase: String, call: Call) {
        reset()
        val key = LabMemory.key(phrase)
        if (!LabMemory.reusable(call)) return
        val name = if (LabMemory.allowedPhrase(key)) key else call.title
        example = LabMemory.Item(name,call)
        validUntil = now() + 90_000
    }
    fun context(words: String, labels: NumberReviewContext.Snapshot?, grid: VoiceGrid.Page?): LabTools.Context {
        val items = memory.items()
        val names = LabMemory.related(words,shortcuts.names(),4)
        val preferences = items.mapNotNull { it.note }
        val style = preferences.filter { it.contains("回答") || it.contains("回复") || it.contains("语气") }
        val notes = (LabMemory.related(words,preferences,2)+style).distinct().take(2)
        if (!LabTools.offer(words)) return LabTools.Context(preferences = notes,offer = false)
        // 只向模型提示相关别名。模型不能保存或修改记忆，也不能读取全部清单。
        val relevant = LabMemory.related(words,items.filter { it.call != null }.map { it.phrase },3)
        return LabTools.Context(names,labels?.targets?.size ?: 0,labels?.sliderNumbers?.sorted().orEmpty(),
            grid?.shape?.count ?: 0,notes,relevant)
    }

    fun teach(command: Teaching, route: VoiceShortcut?): String {
        val item = when (command) {
            is Teaching.Save -> {
                if (route != null) {
                    val name = command.name ?: route.name
                    if (!LabMemory.allowedPhrase(name) || !VoiceShortcut.validName(name)) return "换个简短的操作名称吧"
                    val problem = shortcuts.saveNavigation(route.copy(name=name))
                    if (problem != null) return problem
                    memory.save(LabMemory.Item(name,Call("shortcut",name)))
                    return "记住了，以后说「执行$name」"
                }
                val last = example?.takeIf { now() <= validUntil }
                    ?: return "请先完成要记住的操作"
                last.copy(phrase=command.name ?: last.phrase)
            }
            is Teaching.Alias -> {
                val call = taught(command)
                    ?: return "先做一遍，再说「记住这个操作，叫"+command.phrase+"」"
                LabMemory.Item(command.phrase,call)
            }
            is Teaching.Note -> LabMemory.Item(command.text,note=command.text)
            is Teaching.Forget -> {
                reset()
                val removed = recent.keys.removeAll { LabMemory.key(it) == LabMemory.key(command.name) }
                return if (memory.delete(command.name) || removed) "已忘记这条记忆" else memory.menus.forgetGoal(command.name)
            }
            Teaching.ListItems -> {
                val names = memory.items().map { it.phrase } + memory.menus.entries().map { it.goal }.distinct()
                return if (names.isEmpty()) "还没有保存记忆" else
                    "已保存 ${names.size} 条记忆\n" + names.take(2).joinToString("、").take(38)
            }
        }
        return save(item)
    }
    fun taught(command: Teaching.Alias) = LabMemory.taught(command.target,shortcuts.names())
    fun save(item: LabMemory.Item, explain: Boolean = false): String {
        if (!LabMemory.valid(item)) return "这条不适合保存，请换个简短说法"
        if (!memory.save(item)) return "记忆已满，请先整理一下"
        reset()
        if (explain && item.call != null) return "已记住「"+item.phrase+"」是"+item.call.title
        return if (item.call == null) "记住了这条偏好" else "记住了，说「"+item.phrase+"」就行"
    }
}

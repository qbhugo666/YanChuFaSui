package com.voicecontrol.app

/** Runtime window ids stay in memory; they are never saved as replay targets. */
internal data class RecorderPage(val activity: String, val window: Int, val title: String) {
    fun same(other: RecorderPage): Boolean {
        if (activity.isNotEmpty() && other.activity.isNotEmpty() && activity != other.activity) return false
        if (title.isNotEmpty() && other.title.isNotEmpty()) return title == other.title
        return window == other.window
    }
}

internal class ShortcutNavigation {
    data class Change(val opened: Boolean = false, val back: Boolean = false, val home: Boolean = false)
    var owner = ""
        private set
    private val pages = ArrayList<RecorderPage>(8)
    private var actionAt = -1L
    private var explicitBack = false
    private var explicitLaunch: String? = null
    private var launchAt = -1L

    fun reset() {
        owner = ""
        pages.clear()
        explicitLaunch = null
        actionAt = -1L
    }
    fun launched(pkg: String, time: Long) { explicitLaunch = pkg; launchAt = time }
    fun acted(pkg: String, time: Long, back: Boolean = false) {
        if (pkg != owner || time < actionAt) return
        actionAt = time
        explicitBack = back
    }

    fun enter(pkg: String, page: RecorderPage?, isOrigin: Boolean, launchable: Boolean, time: Long,
              isHome: Boolean = false): Change {
        if (owner != pkg) {
            val explicit = explicitLaunch == pkg && time - launchAt in 0..4000
            val opened = owner.isNotEmpty() && launchable && !isOrigin && !explicit
            val home = isHome && owner.isNotEmpty() && !explicit &&
                !(explicitBack && actionAt >= 0 && time - actionAt in 0..4000)
            if (!isOrigin || explicit) explicitLaunch = null
            owner = pkg
            pages.clear()
            actionAt = -1L
            explicitBack = false
            if (page != null && !isOrigin) pages.add(page)
            return Change(opened = opened, home = home)
        }
        if (page == null || isOrigin) return Change()
        val last = pages.lastOrNull()
        if (last != null && last.same(page)) {
            if (page.title.isNotEmpty() || last.title.isEmpty()) pages[pages.lastIndex] = page
            return Change()
        }
        val previous = pages.getOrNull(pages.lastIndex - 1)
        val returned = previous != null && (previous.same(page) ||
            (page.activity.isNotEmpty() && page.activity == previous.activity && page.activity != last?.activity &&
                (previous.title.isEmpty() || page.title.isEmpty() || previous.title == page.title)))
        val causalWindow = if (explicitBack) 4_000L else 800L
        val inferred = returned && (actionAt < 0 || time - actionAt !in 0..causalWindow)
        if (returned) {
            pages.removeAt(pages.lastIndex)
            pages[pages.lastIndex] = page
        } else {
            if (pages.size == 8) pages.removeAt(0)
            pages.add(page)
        }
        actionAt = -1L
        return Change(back = inferred)
    }
}

/** Prefer the actual Back click even when Android delivers it after the window change. */
internal class InferredReturn {
    private data class Return(val at: Long, val step: ShortcutStep.System)
    private var pending: Return? = null
    private var emitted: Return? = null
    val waiting get() = pending != null
    fun reset() { pending = null; emitted = null }
    fun schedule(time: Long, step: ShortcutStep.System) { pending = Return(time, step) }
    fun flush(): ShortcutStep.System? {
        val previous = pending ?: return null
        pending = null
        emitted = previous
        return previous.step
    }
    fun acceptClick(time: Long, owner: String): Boolean {
        fun matches(r: Return?) = r != null && r.step.owner == owner && time - r.at in -500..48
        if (matches(pending)) { pending = null; return true }
        if (matches(emitted)) { emitted = null; return false }
        return true
    }
}

internal object RecordedBack {
    private val labels = setOf("返回", "向上导航", "返回上一级", "返回上一页", "back", "navigate up", "go back", "navigate back")
    private val ids = setOf("back", "nav_back", "back_button", "back_button_container")
    fun described(label: String?) = label?.trim()?.lowercase() in labels
    fun system(pkg: String, id: String?, label: String?) = pkg == "com.android.systemui" &&
        (id?.substringAfterLast('/') in ids || described(label))
}

internal fun VoiceShortcut.rememberStart(app: ShortcutStep.OpenApp): VoiceShortcut =
    if (autoStart && component.isEmpty() && steps.isEmpty()) copy(app = app.label, component = app.component) else this

internal fun VoiceShortcut.beforeOpen(origin: String, floor: Int): VoiceShortcut {
    val kept = steps.toMutableList()
    while (kept.size > floor) {
        val step = kept.last().action()
        val launcherStep = when (step) {
            is ShortcutStep.Swipe -> step.owner == origin
            is ShortcutStep.Captured -> step.data.target.page.owner == origin &&
                step.data.kind in setOf(RecordedKind.TAP, RecordedKind.SCROLL)
            else -> false
        }
        if (!launcherStep) break
        kept.removeAt(kept.lastIndex)
    }
    return if (kept.size == steps.size) this else copy(steps = kept)
}

internal fun VoiceShortcut.needsInitialLaunch(active: String?): Boolean {
    if (component.isEmpty()) return false
    if ((steps.firstOrNull()?.action() as? ShortcutStep.OpenApp)?.component == component) return false
    return !autoStart || component == VoiceShortcut.HOME || component.substringBefore('/') != active
}

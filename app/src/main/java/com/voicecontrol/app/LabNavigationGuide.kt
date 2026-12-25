package com.voicecontrol.app

import com.voicecontrol.app.LabNavigator.Screen
import com.voicecontrol.app.LabNavigator.Target

/** 按这一次看到的页面选下一步。只保存菜单名称，不保存坐标、消息或联系人。 */
internal class LabNavigationGuide(private val goal: String?) {
    private var returned = false
    private var asked = false
    private val visited = mutableSetOf<String>()
    val canSave get() = !returned

    sealed class Step {
        data class Open(val target: Target) : Step()
        object Back : Step()
        data class Ask(val prompt: Question) : Step()
        object Unclear : Step()
    }

    data class Question(val screen: Screen, val text: String, val choices: List<Target>) {
        // 回答只选这一刻提供的入口。即使回复的是编号，也不套用到新的屏幕上。
        fun answer(words: String, current: Screen): Step? {
            if (current != screen) return null
            val reply = LabPolicy.clean(words).replace(" ","")
            if (choices.isEmpty()) {
                return if (current.back != null &&
                    reply in setOf("返回","返回上页","返回上一页","先返回","返回继续")) Step.Back else null
            }
            val chosen = choices.singleOrNull { target ->
                listOf("","选","去","点","先点","点击","打开").any { reply == it + target.label }
            } ?: return null
            return if (current.uniqueTarget(chosen.id) == chosen) Step.Open(chosen) else null
        }
    }

    fun moved(step: Step) {
        when (step) {
            Step.Back -> returned = true
            is Step.Open -> visited.add(step.target.label)
            is Step.Ask -> asked = true
            else -> Unit
        }
    }

    // 常用入口只提供方向，必须能在本页找到唯一对应的真实控件。
    private fun section(screen: Screen): String? {
        if (screen.packageName != "com.tencent.mm") return null
        return when (goal) {
            "朋友圈","微信朋友圈","视频号","看一看","搜一搜" -> "发现"
            "我的收藏","收藏","设置" -> "我"
            else -> null
        }
    }

    private fun unique(screen: Screen, label: String): Target? =
        LabPolicy.direct(screen,label)?.takeIf { label !in screen.unavailable &&
            label !in visited && screen.title != label && screen.uniqueTarget(it.id) == it }

    fun next(screen: Screen): Step {
        // 系统设置可能保留上次打开的子页。直接目标已由 LabTask 优先核对。
        // 仅在设置首页且只有一个完整、可用的显示入口时，才在本机走这一步。
        if (screen.packageName == "com.android.settings" && !screen.hasDraft &&
            goal in LabSettingsMenus.font && (screen.title == null || LabPolicy.equivalent(screen.title,"设置")) &&
            visited.none { it in LabSettingsMenus.displayParents } &&
            screen.unavailable.none { it in LabSettingsMenus.displayParents }) {
            val parent = screen.targets.singleOrNull { it.label in LabSettingsMenus.displayParents }
            if (parent != null && unique(screen,parent.label) == parent) return Step.Open(parent)
        }
        val parent = section(screen)
        if (!screen.editorOpen && parent != null && screen.title != parent) {
            val row = unique(screen,parent)
            if (row != null && screen.targets.any { it.label != parent &&
                    it.label in setOf("通讯录","发现","我") }) return Step.Open(row)
        }
        if (visited.isNotEmpty() || returned || screen.back == null || goal == null) return Step.Unclear
        if (screen.hasDraft) return askBack(screen)
        // 只在明确要去主导航、当前却是子页时自动退一层。底部已在主导航时绝不退。
        if (parent != null && screen.editorOpen) return Step.Back
        return Step.Unclear
    }

    private fun askBack(screen: Screen): Step {
        if (asked || returned || screen.back == null || visited.isNotEmpty()) return Step.Unclear
        val line = if (screen.hasDraft) "有未发的文字，要返回吗？" else "这里没找到，要返回再找吗？"
        return Step.Ask(Question(screen,"$line\n说「返回上页」或「取消」",emptyList()))
    }

    /** 模型没选出下一步时只问一次，答案必须对应原页面的候选。 */
    fun clarify(screen: Screen, candidates: List<Int> = emptyList()): Step {
        if (asked || goal == null) return Step.Unclear
        if (screen.editorOpen || screen.hasDraft) return askBack(screen)
        // 建议只能挑原页面中两个确实可见的入口。提问和答复都使用本机读出的名称。
        val options = if (candidates.isNotEmpty()) {
            if (candidates.size != 2 || candidates.distinct().size != 2) return Step.Unclear
            candidates.map { id ->
                val item = screen.uniqueTarget(id) ?: return Step.Unclear
                if (unique(screen,item.label) != item || LabPolicy.equivalent(goal,item.label)) return Step.Unclear
                item
            }
        } else listOf("发现","我","我的","个人中心","设置","更多","首页","通用","外观","显示与亮度","辅助功能")
            .mapNotNull { unique(screen,it) }.filterNot { LabPolicy.equivalent(goal,it.label) }.take(2)
        if (options.isEmpty()) return askBack(screen)
        val line = if (options.size == 1) "从「${options[0].label}」找吗？\n说「${options[0].label}」或「取消」"
            else "从哪里找「$goal」？\n说「${options[0].label}」或「${options[1].label}」"
        return Step.Ask(Question(screen,line,options))
    }
}

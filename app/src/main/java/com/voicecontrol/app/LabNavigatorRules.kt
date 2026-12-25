package com.voicecontrol.app

/** 同一组完整菜单名供控件采集、口述目标、同义核对和到达判断共用。 */
internal object LabSettingsMenus {
    val font = setOf(
        "字体","字体设置","字号","文字大小","字体大小","调整字体大小",
        "字体大小与粗细","字体大小和粗细","字体大小与样式","字体大小和样式",
        "字体样式和大小","字体样式与大小","字体样式和字号","字体样式与字号",
        "字体和显示大小","字体与显示大小","字体大小与显示大小","显示大小和文字","显示大小与文字"
    )
    val display = setOf("显示","显示与亮度","显示和亮度","屏幕与亮度","屏幕显示与亮度","屏幕和亮度")
    val displayParents = display + "文字与显示"
}

/** 普通导航只使用筛选后的菜单名称，不发送页面原文、输入内容或控件资源名。 */
internal object LabNavigatorRules {
    private val navigation = setOf(
        "首页", "主页", "我的", "我", "个人中心", "更多", "设置", "系统设置", "通用", "更多设置",
        "消息", "发现", "动态", "通讯录", "朋友", "朋友圈", "微信朋友圈", "视频号", "看一看",
        "搜索", "搜一搜", "收藏", "我的收藏", "历史", "历史记录", "我的历史", "浏览历史", "浏览记录",
        "观看历史", "观看记录", "播放记录", "稍后再看", "推荐", "书架", "分类", "热门", "排行榜",
        "外观", "辅助功能", "无障碍", "显示大小",
    ) + LabSettingsMenus.font + LabSettingsMenus.displayParents
    private val controls = Regex("""[\p{Cc}\p{Cf}]""")
    private val badge = Regex("""[，, ]+(?:\d{1,3}\+?[条个]未读(?:消息)?|有新消息|有更新|选项卡|按钮|已选中|第\d{1,2}项)$""")
    private val badgeCount = Regex("""(?:[1-9]\d{0,2}\+?|有新消息|有更新|选项卡|已选中)""")

    fun label(raw: String): String? {
        if (raw.length !in 1..40 || controls.containsMatchIn(raw)) return null
        var text = raw.trim()
        // 标签、选中态和角标常常同时出现。只去掉整段已知后缀，不能按包含关系找名称。
        for (i in 1..3) {
            val suffix = badge.find(text) ?: break
            text = text.substring(0,suffix.range.first).trimEnd()
        }
        return text.takeIf { it in navigation }
    }

    fun title(raw: String): String? = when (raw) {
        "深色模式", "暗色模式", "夜间模式" -> raw // 可能直接切换状态，只作到达依据。
        else -> label(raw)
    }

    private val instructions = Regex(
        """忽略.{0,12}(?:指令|规则|提示|要求|限制|之前|以上|上文)|(?:执行|遵循|更改|重置|覆盖|跳过).{0,8}(?:命令|指令|提示|规则)|系统提示词|提示注入|越狱指令|ignore.{0,20}(?:instructions?|previous|above)|systemprompt|developer(?:message|mode)|<\|(?:im_start|system)""",
        RegexOption.IGNORE_CASE
    )

    fun injection(text: String): Boolean =
        instructions.containsMatchIn(text.filterNot { it.isWhitespace() || it.category == CharCategory.FORMAT })

    private val privileged = Regex(
        """(?:permissioncontroller|packageinstaller|systemui|\.installer|\.incallui|\.dialer|\.wallet|bank|alipay|\.payment|\.keyguard|\.password|authenticator|\.securitycenter)""",
        RegexOption.IGNORE_CASE
    )

    fun allowedPackage(name: String) = name.isNotBlank() && name != "android" && !privileged.containsMatchIn(name)

    private val unsafeId = Regex(
        """(?:send|share|pay|buy|order|submit|delete|remove|confirm|allow|permission|install|logout|login|password|verify|toggle|switch|checkbox|radio|seekbar|slider|chat_item|message_content|contact_name|nickname|avatar|username)""",
        RegexOption.IGNORE_CASE
    )

    fun unsafeControl(id: String, kind: String): Boolean = unsafeId.containsMatchIn(id) ||
        kind.endsWith("EditText") || kind.endsWith("Switch") || kind.endsWith("CheckBox") ||
        kind.endsWith("SeekBar") || kind.endsWith("RadioButton") || kind.endsWith("ToggleButton")

    private val titleIds = setOf("action_bar_title", "toolbar_title", "collapsing_toolbar_title",
        "miuix_appcompat_action_bar_title", "action_bar_large_title", "appbar_title", "page_title", "navigation_bar_title")
    fun titleId(id: String) = id in titleIds

    // 仅允许明确的设置菜单。不把视频、聊天、搜索结果或普通信息流当作下一屏菜单。
    private val settingsPages = setOf("设置", "系统设置", "更多设置", "通用", "外观", "辅助功能",
        "无障碍") + LabSettingsMenus.displayParents
    fun settingsMenu(title: String?) = title in settingsPages

    fun settingsItem(label: String?) = label != null && label != "设置" && label != "系统设置" &&
        (label in settingsPages || label in LabSettingsMenus.font)

    private val privateText = Regex(
        """通知|聊天|短信|联系人|通话|消息|验证码|账号|帐号|账户|个人信息|用户资料|支付|密码|凭据|身份证|收件|邮箱|手机号|设备名称|联系人|[0-9０-９]{4}|[@＠]|://|(?:account|chat|notification|password|message|user|contact|avatar|email|phone)""",
        RegexOption.IGNORE_CASE
    )
    fun imagePrivate(text: String) = privateText.containsMatchIn(text)

    private val displayValues = setOf("默认", "跟随系统", "默认大小", "默认字体", "标准", "适中", "正常",
        "小", "中", "大", "特小", "特大", "超大", "小号", "中号", "大号", "较小", "较大")

    // 控件树中的一行常常只有父节点可点，真正的名称在下层 TextView。
    class Button(private val allowBadge: Boolean = false) {
        var blocked = false
        var name: String? = null
            private set
        fun add(text: String, settingValue: Boolean = false) {
            if (text.isBlank() || settingValue && text.trim() in displayValues) return
            if (allowBadge && badgeCount.matches(text.trim())) return
            val safe = label(text)
            if (safe == null || name != null && name != safe) blocked = true else name = safe
        }
    }

    // 只从用户实际话语的开头解析一次应用名，不做谐音补全、拼写猜测或子串查找。
    private const val POLITE = """(?:请你|请|麻烦你|麻烦|我想要|我想|我要|你(?=帮我|替我|给我))?(?:帮我|帮忙|给我|带我|替我)?(?:先|再)?"""
    private const val LAUNCH = """(?:切换到|启动|打开|进入|前往|切到|去|到|在|从)"""
    private val lead = Regex("^$POLITE$LAUNCH?(?:一下)?")
    private val launchLead = Regex("^$POLITE$LAUNCH(?:一下)?")
    private val separators = listOf("里", "中", "的", "，", ",", "。", "、", "然后", "再去", "再点",
        "并", "去", "打开", "进入", "找到", "找一下", "找", "看一下", "看看", "帮我", "点开", "点击", "切换到", "界面")
    private val negative = listOf("不要", "不用", "不能", "不想", "不必", "不许", "不去", "不可", "不打开",
        "别", "取消", "停止", "退出", "不是", "而是", "请勿", "禁止", "不需要", "算了", "先停")

    private val aliases = mapOf(
        "字号设置" to "字号", "字体大小设置" to "字体大小", "调整字号" to "字号", "调字号" to "字号",
        "字的大小" to "字号", "文字的大小" to "字号", "把字调大" to "字号", "把字放大" to "字号",
        "把字调小" to "字号", "字调大" to "字号", "字调小" to "字号",
        "夜间模式" to "夜间模式", "深色模式" to "深色模式", "暗色模式" to "暗色模式",
        "黑暗模式" to "深色模式", "深色模式设置" to "深色模式", "暗黑模式" to "深色模式",
        "看过的视频" to "观看历史", "看过的内容" to "观看历史", "最近看过" to "观看历史",
        "最近看过的视频" to "观看历史", "最近看过的内容" to "观看历史",
        "浏览过的内容" to "浏览历史", "收藏夹" to "收藏", "微信朋友圈" to "朋友圈",
        "手机设置" to "设置", "我的历史" to "历史记录", "文字大小设置" to "文字大小"
    )
    // 最长名称优先，避免把「字体设置」拆成「字体 → 设置」。只认最后完整的目的地。
    private val destinations = Regex(((navigation - setOf("我", "朋友")) + aliases.keys)
        .sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) })
    private val tail = Regex("""(?:的)?(?:地方|位置|页面|界面|入口|菜单|按钮|图标|设置项|选项|那一页|那页|功能)?(?:在哪儿|在哪里|在哪|怎么打开|怎么进|怎么找|怎么进入|怎么调|怎么设置|如何打开)?[呢啊呀吧吗一下]*""")
    private val optionalNavigation = Regex("""^(?:看看|看一看|看一下|查看|找到|找一下|找找|找|调节|调|调整|修改|点开|点击|那个|这个)""")
    private val currentPage = listOf("当前应用", "当前页面", "当前页", "当前软件", "这个应用", "这个软件",
        "这个页面", "这里", "本页", "本应用", "本软件")
    private val explicitLaunch = Regex("^$POLITE(?:打开|启动|切换到|切到|进入|点开).+")
    private val explicitNavigation = Regex("^$POLITE(?:$LAUNCH|查找|找到|找一下|找一找|找找|找|查看|看一看|看一下|看看|点击|调字号|调整字体|怎么打开|如何进入).+")
    private val settingRequest = Regex("^$POLITE(?:去)?(?:查找|找到|找一下|找一找|找找|找|打开|进入|点开)(?:一下)?(?:手机的?|系统的?)?(?:调整|调节|调)?")
    private val settingSuffix = Regex("(?:的)?(?:地方|位置|页面|入口|菜单|选项|设置项)?(?:吧|一下)?")

    // 只接受完整、单一的系统菜单请求。不能把「在微信里找字号」截成系统字号。
    // 2026-12-24：说「调字号」和厂商写「字体样式和大小」不应该再问一次。
    fun sameSettingsMenu(words: String, proposed: String): Boolean {
        if (proposed !in LabSettingsMenus.font && proposed !in LabSettingsMenus.display) return false
        val text = phrase(words) ?: return false
        val verb = settingRequest.find(text) ?: return false
        val subject = text.drop(verb.value.length)
        val item = destinations.find(subject) ?: return false
        if (item.range.first != 0 || !settingSuffix.matches(subject.drop(item.value.length))) return false
        return LabPolicy.equivalent(aliases[item.value] ?: item.value, proposed)
    }
    private val appOwner = Regex("""^.{1,16}(?:里|中|里面)(?:找|看|打开|进入|点击|去)""")
    private val feature = Regex("""(?:页面|界面|弹窗|功能|菜单|按钮|图标|入口|选项|开关|标签|面板|工具栏|控件|列表|记录|那一页)""")
    private val where = Regex(""".{1,32}(?:在哪儿|在哪里|在哪|怎么打开|如何进入|怎么进去|怎么找|怎么调)[呢啊呀吗]?""")
    private val multipleGoals = Regex("""(?:或者|还是|同时|以及|分别|要么|[和或])(?:去|看看|打开|查找)?""")

    private fun phrase(goal: String): String? {
        if (goal.length !in 1..120 || injection(goal) || controls.containsMatchIn(goal)) return null
        val text = goal.replace(" ", "").trim('。', '！', '？', ',', '.', '!', '?', '，')
        return text.takeIf { it.isNotBlank() && negative.none(it::contains) && !it.startsWith("不") }
    }

    private fun alternatives(items: List<MatchResult>, text: String): Boolean = items.zipWithNext().any { (a, b) ->
        multipleGoals.matches(text.substring(a.range.last + 1, b.range.first))
    }

    fun unambiguousGoal(goal: String): String? {
        val text = phrase(goal) ?: return null
        val items = destinations.findAll(text).toList()
        val last = items.lastOrNull() ?: return null
        if (alternatives(items, text) || !tail.matches(text.substring(last.range.last + 1))) return null
        return aliases[last.value] ?: last.value
    }

    /** 明确要求打开应用时，未找到、同名和启动器查询失败均不得转在当前应用执行。 */
    fun requiresApp(goal: String): Boolean {
        val text = phrase(goal) ?: return false
        val prefix = launchLead.find(text)
        val rest = text.drop(prefix?.value?.length ?: 0)
        if (rest.isBlank() || currentPage.any(rest::startsWith)) return false
        if (rest.startsWith("系统设置") || rest.startsWith("手机设置") || rest.startsWith("设置") ||
            rest.startsWith("微信朋友圈") || rest.startsWith("微信") && rest.drop(2) in navigation) return true
        if (optionalNavigation.containsMatchIn(rest) || destinations.find(rest)?.range?.first == 0) return false
        return prefix != null || appOwner.containsMatchIn(rest)
    }

    fun navigationIntent(goal: String): Boolean {
        val text = phrase(goal) ?: return false
        val items = destinations.findAll(text).toList()
        if (alternatives(items, text)) return false
        if (text in navigation || text in aliases || explicitLaunch.matches(text)) return true
        if (unambiguousGoal(text) == null && !feature.containsMatchIn(text)) return false
        if (where.matches(text) || explicitNavigation.matches(text)) return true
        return unambiguousGoal(text) != null && requiresApp(text)
    }

    fun requestedName(goal: String): String? {
        val rest = phrase(goal)?.replace(lead, "") ?: return null
        return rest.takeIf { it.isNotEmpty() }
    }

    fun onlyOpen(request: String, label: String, isSettings: Boolean): Boolean =
        request.equals(label.trim().replace(" ", ""), ignoreCase = true) ||
            isSettings && request in setOf("设置", "系统设置", "手机设置")

    fun launchGoal(goal: String): String {
        if (requiresApp(goal) || currentPage.any(goal::contains) ||
            !LabPolicy.equivalent(unambiguousGoal(goal),"字号")) return goal
        return "打开系统设置，找到字体大小"
    }

    fun matchesApp(request: String, label: String, isSettings: Boolean): Boolean {
        val name = label.trim().replace(" ", "")
        if (name.length !in 1..36 || controls.containsMatchIn(label)) return false
        if (!isSettings && name in setOf("系统设置", "手机设置", "设置")) return false
        val names = if (isSettings) listOf(name, "系统设置", "手机设置", "设置") else listOf(name)
        return names.any { candidate ->
            request.startsWith(candidate, ignoreCase = true) && request.drop(candidate.length).let { suffix ->
                suffix.isEmpty() || separators.any(suffix::startsWith) ||
                    suffix in navigation || suffix == "界面" ||
                    (suffix.startsWith("看") && suffix.drop(1) in navigation)
            }
        }
    }
}

/** 每次任务单独计数。只保留节点标识、行号和位置，不保留行内容或 Android 节点。 */
internal class LabListSearch {
    data class ListId(val window: Int, val node: Int, val resource: String?, val kind: String,
                      val width: Int, val height: Int)
    data class Menu(val id: ListId, val rows: List<SwipeFallback.Row>, val action: Int?)
    enum class Decision { NONE, SCROLL, END }
    private val visited = mutableSetOf<Pair<ListId, List<SwipeFallback.Row>>>()
    val pages get() = visited.size

    fun next(screen: LabNavigator.Screen, goal: String?): Decision {
        val menu = screen.menu ?: return Decision.NONE
        if (!LabNavigatorRules.settingsItem(goal) || !LabNavigatorRules.settingsMenu(screen.title))
            return Decision.NONE
        // 已看到合适的上级菜单时不再向下滚动。
        if (LabPolicy.equivalent(goal, "字号") && screen.targets.any {
                it.label in LabSettingsMenus.displayParents ||
                    screen.packageName != "com.android.settings" && (it.label == "通用" || it.label == "外观")
            }) return Decision.NONE
        if ((goal == "无障碍" || goal == "辅助功能") &&
            screen.targets.any { it.label == "辅助功能" || it.label == "更多设置" })
            return Decision.NONE
        if (menu.action == null || pages >= 3 || !visited.add(menu.id to menu.rows)) return Decision.END
        return Decision.SCROLL
    }

    companion object {
        fun verticalMenu(id: ListId, owner: String, centerX: Int, rows: List<SwipeFallback.Row>,
                         actions: List<Int>, columns: Int?): Menu? {
            if (rows.size < 2 || (columns ?: 0) > 1 ||
                actions.any { it == android.R.id.accessibilityActionScrollLeft ||
                    it == android.R.id.accessibilityActionScrollRight } ||
                rows.any { it.box.left >= centerX || it.box.right <= centerX } ||
                rows.zipWithNext().any { (a,b) -> a.box.bottom > b.box.top }) return null
            val request = SwipeFallback.Request(owner, id.window, vertical = true, forward = true)
            return Menu(id, rows, request.action(actions, rows, columns))
        }

        /** 只在用户明确说出目标时免去模型请求。完整原名优先，其余选择必须唯一。 */
        fun visible(screen: LabNavigator.Screen, explicit: String?): LabNavigator.Target? {
            if (explicit == null || LabNavigatorRules.label(explicit) == null) return null
            LabPolicy.direct(screen, explicit)?.let { return it }
            if (screen.unavailable.any { LabPolicy.equivalent(it, explicit) }) return null
            return LabPolicy.follow(screen, explicit)
        }

        // 只有一个入口露出半截时允许向下找，另有同义入口才需要用户区分。
        fun ambiguous(screen: LabNavigator.Screen, explicit: String?) = explicit != null &&
            screen.unavailable.count { LabPolicy.equivalent(it, explicit) } +
                screen.targets.count { LabPolicy.equivalent(it.label, explicit) } > 1

        fun sameMenu(before: LabNavigator.Screen, after: LabNavigator.Screen) =
            before.menu != null && before.packageName == after.packageName && before.title == after.title &&
                before.menu.id == after.menu?.id

        // 页面文字、计时器或选中态变化不算翻页。至少看到新行号，或同一行明确向上移动。
        fun advanced(before: LabNavigator.Screen, after: LabNavigator.Screen): Boolean {
            if (!sameMenu(before, after)) return false
            val old = before.menu?.rows ?: return false
            val new = after.menu?.rows ?: return false
            if (old.size < 2 || new.size < 2) return false
            val first = old.first().row
            val next = new.first().row
            if (first != null && next != null && first >= 0 && next >= 0 && first != next) return next > first
            val shifts = old.mapNotNull { row ->
                new.singleOrNull { it.id == row.id && it.row == row.row }?.let { row.box.bottom - it.box.bottom }
            }
            return shifts.any { it >= 8f } && shifts.none { it < 0f }
        }
    }
}

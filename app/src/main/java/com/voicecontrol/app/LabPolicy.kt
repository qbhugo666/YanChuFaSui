package com.voicecontrol.app

import org.json.JSONObject

/** 小助手的模型只返回受限的页面选择，不能编造语音命令。语音识别另走原有口令入口。 */
internal object LabPolicy {
    data class Request(val goal: String = "")
    private val punctuation = charArrayOf('，','。','！','？',',','.','!','?','、','：',':',' ')
    fun clean(text: String) = text.trim().trim(*punctuation)
    // 看屏问句保留语气，不让「点这个？」在清理标点后变成直接执行。
    fun objective(text: String): String {
        val value = clean(text)
        return if (LabVisual.screenPrefix(value) != null && text.any { it == '？' || it == '?' }) "$value？" else value
    }
    fun request(text: String): Request? {
        val word = clean(text)
        return when {
            word == "小助手" -> Request()
            word.startsWith("小助手") -> Request(objective(text.trimStart(*punctuation).drop(3)))
            else -> null
        }
    }
    fun stop(text: String) = clean(text) in stops
    /** 只有在助手内的完整口令才能单独退回普通控制。「退出」仍结束整个会话。 */
    fun leaveAssistant(text: String) = when (clean(text)) {
        "退出助手", "退出小助手", "结束助手", "结束小助手", "停止助手" -> true
        else -> false
    }
    // 进入后省去唤醒词。只让明确的请求进入 AI，原有点击、普通命令和听写仍走原入口。
    private val correction = Regex("""^(?:不对[，, ]*)?(?:改成|改为|换成|改去|还是去)[，, ]*""")
    fun followUp(text: String): Request? {
        // 改口必须重新给出完整的目标，不沿用上次看屏许可、动作或旧坐标。
        val goal = objective(text.trimStart(*punctuation).replaceFirst(correction,""))
        if (goal.isBlank() || stop(goal) || leaveAssistant(goal)) return null
        return if (LabVisual.screenPrefix(goal) != null ||
            LabPolicy.canAsk(goal) && LabNavigatorRules.navigationIntent(goal)) Request(goal) else null
    }
    private val stops = setOf("停止操作","取消操作","停止任务","停止助手","停止","停下","停一下","暂停","取消","算了","等一下","不要了","取消输入")
    private val sensitive = Regex("删除|清空|转账|付款|支付|密码|口令|验证码|下单|购买|充值|发消息|发送|回复|打电话|拨打|拨号|授权|权限|安装|卸载|登录|退出|确认|提交|分享给|点[个]?赞|发布|红包|密钥|银行卡|身份证|录屏|重置|关机|格式化|(?:[0-9０-９一二三四五六七八九零幺][\\s-]*){6}|[<>{}\\[\\]@]|://|sk-|不要|取消|禁止|别帮|别去|不想|不许",RegexOption.IGNORE_CASE)
    fun canAsk(goal: String) = goal.length in 2..88 && !sensitive.containsMatchIn(goal) &&
        !goal.startsWith("别") && !goal.startsWith("不") && goal.none { it.isISOControl() }

    // 复用的只是一段已核对过的菜单标签路径，不执行坐标、系统命令或远程脚本。
    private val groups = listOf(
        LabSettingsMenus.font, LabSettingsMenus.display,
        setOf("朋友圈","微信朋友圈"),setOf("浏览历史","历史记录","历史","浏览记录","观看历史","播放记录","观看记录"),
        setOf("我的收藏","收藏"), setOf("首页","主页"), setOf("搜一搜","搜索"),
        setOf("系统设置","设置"),setOf("深色模式","暗色模式","夜间模式")
    )
    fun equivalent(a: String?, b: String) = a != null && (a == b || groups.any { a in it && b in it })
    fun mentioned(goal: String,label: String) = label.length >= 2 && (goal.contains(label) ||
        groups.any { names -> label in names && names.any(goal::contains) })

    data class Plan(val id: Int, val destination: String, val next: List<String>,
                    val ask: List<Int> = emptyList())
    fun parse(raw: String): Plan? = runCatching {
        require(raw.length in 2..650 && raw.trim().let { it.startsWith('{') && it.endsWith('}') })
        val obj = JSONObject(raw)
        val fields = obj.keys().asSequence().toSet()
        if (fields == setOf("ask")) {
            val pair = obj.getJSONArray("ask")
            require(pair.length() == 2)
            val choices = List(2) { pair.get(it) as Int }
            require(choices.all { it in 1..1000 } && choices[0] != choices[1])
            return@runCatching Plan(0,"",emptyList(),choices)
        }
        require(fields == setOf("id","destination","next"))
        val id = obj.get("id") as Int
        require(id in 1..1000)
        val destination = obj.get("destination") as String
        require(LabNavigatorRules.title(destination) == destination)
        val arr = obj.getJSONArray("next")
        require(arr.length() <= 3)
        val next = (0 until arr.length()).map { arr.get(it) as String }
        require((next + destination).all { it.length in 1..20 && it.all(Char::isLetterOrDigit) &&
            !sensitive.containsMatchIn(it) })
        require(next.distinct().size == next.size && next.all { LabNavigatorRules.label(it) == it })
        Plan(id, destination, next)
    }.getOrNull()
    fun direct(screen: LabNavigator.Screen, expected: String?): LabNavigator.Target? {
        if (expected == null || LabNavigatorRules.label(expected) != expected) return null
        return screen.targets.singleOrNull { it.label == expected }
    }
    fun follow(screen: LabNavigator.Screen, expected: String) =
        screen.targets.singleOrNull { equivalent(it.label, expected) && LabNavigatorRules.label(it.label) == it.label }
}

/** 每次只允许一个任务，取消、超时或界面变化后旧答复无法继续。 */
internal class LabProgress(private val start: Long) {
    private val seen = mutableSetOf<Pair<String,Int>>()
    var requests = 0
        private set
    fun active(now: Long) = now - start in 0L until 35_000L
    fun request(now: Long): Boolean {
        if (!active(now) || requests >= 4) return false
        requests++
        return true
    }
    fun allow(page: String, id: Int, now: Long): Boolean =
        active(now) && seen.size < 6 && seen.add(page to id)
}

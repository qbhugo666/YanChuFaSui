package com.voicecontrol.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/** 用户明示保留的做法和偏好，跟模型账号、聊天记录、快捷操作草稿分别保存。 */
internal class LabMemory(private val data: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("assistant_memory",Context.MODE_PRIVATE))
    val menus = LabMenuMemory(data)
    data class Item(val phrase: String, val call: LabTools.Call? = null, val note: String? = null) {
        fun encode(): String = JSONObject().put("phrase",phrase).put("note",note)
            .put("action",call?.action).put("arg",call?.arg).toString()
        val description get() = if (call == null) note.orEmpty() else "$phrase → "+call.title
    }
    fun items(): List<Item> = data.all.asSequence().filter { it.key != LabMenuMemory.KEY }
        .mapNotNull { decode(it.value as? String) }
        .take(MAX).sortedBy { it.phrase }.toList()
    fun save(item: Item): Boolean {
        if (!valid(item)) return false
        val key = key(item.phrase)
        if (key == LabMenuMemory.KEY || !data.contains(key) && data.all.keys.count { it != LabMenuMemory.KEY } >= MAX) return false
        data.edit().putString(key,item.encode()).apply()
        return true
    }
    fun delete(phrase: String): Boolean {
        val key = key(phrase)
        if (key == LabMenuMemory.KEY || !data.contains(key)) return false
        data.edit().remove(key).apply()
        return true
    }

    fun recall(words: String): LabTools.Call? {
        if (!allowedPhrase(words)) return null
        val id = key(words)
        return decode(data.getString(id,null))?.takeIf { key(it.phrase) == id }?.call
    }

    /** 只给本人教过的导航换说法。必须完整说出同一个对象，不能借两个相同的字执行别的动作。 */
    fun opening(words: String): LabTools.Call? {
        if (!LabTools.offer(words) || LabConversation.asking(words) || !allowedPhrase(words)) return null
        val target = objectOf(words) ?: return null
        val matches = items().filter { it.call != null && objectOf(it.phrase) == target }
        return matches.map { it.call }.distinct().singleOrNull()?.takeIf { it.action == "navigate" }
    }

    companion object {
        const val MAX = 100
        private val polite = Regex("^(?:麻烦你?|请你?)?(?:帮我|给我|替我)?")
        private val opening = Regex("""(?:我想要?|我要)?(?:去|先|再)?(?:打开|启动|进入|开|看看|看一看|看|刷刷|刷)(?:一下|一?会儿?|一小会儿?)?([一-鿿a-zA-Z0-9]{2,16}?)(?:看看|一下)?""")
        private val indirect = Regex("这个|那个|这边|那边|刚才|上次|当前|这里|那里|屏幕|这页|然后|或者|还是|顺便|[它他她]")
        private fun objectOf(text: String) = opening.matchEntire(key(text))?.groupValues?.get(1)
            ?.takeUnless { indirect.containsMatchIn(it) }
        private val forbidden = Regex("支付|付款|转账|下单|密码|身份|口令|验证码|密钥|银行卡|助记词|电话号码|住址|邮箱|地址|私钥|粘贴|删除|清空|安装|卸载|授权|同意|允许|发消息|确认|提交|拨打")
        private val nonCommand = Regex("别|不要|不许|禁止|请勿|取消|不用|不能|怎么|如何|什么|为什么|以前|刚才|昨天|如果|比如|假如|以后|记住|忘掉|忘记|[?？]|[吗呢嘛]$")
        private val reserved = setOf("退出","退出助手","停止","停止操作","暂停","完成","继续","输入","听写","小助手","确认执行","记住这个操作")
        private val reusable = (LabTools.commands.keys - setOf("tap","double_tap","long_press","exit_session",
            "lock_screen","grid_back") - LabTools.edits) + setOf("screen_record","navigate","panel","shortcut","grid_layout")
        fun key(text: String) = LabVisual.spoken(text).replaceFirst(polite,"").removeSuffix("吧")
        fun allowedPhrase(text: String): Boolean {
            val name = key(text)
            return name.length in 2..32 && name !in reserved && !name.startsWith("不") &&
                LabDialogue.safeText(text) && !nonCommand.containsMatchIn(name) && !forbidden.containsMatchIn(name)
        }
        fun reusable(call: LabTools.Call) = call.action in reusable && LabTools.valid(call) &&
            !forbidden.containsMatchIn(call.arg)
        fun valid(item: Item): Boolean {
            if (item.call != null) return item.note == null && allowedPhrase(item.phrase) && reusable(item.call)
            val text = item.note ?: return false
            return text == item.phrase && text.length in 2..60 && LabDialogue.safeText(text) &&
                !forbidden.containsMatchIn(text) && key(text).isNotBlank()
        }
        fun decode(encoded: String?): Item? = runCatching {
            if (encoded == null || encoded.length > 1024) return null
            val obj = JSONObject(encoded)
            val call = if (obj.has("action")) LabTools.Call(obj.getString("action"),obj.getString("arg")) else null
            Item(obj.getString("phrase"),call,if (obj.has("note")) obj.getString("note") else null).takeIf(::valid)
        }.getOrNull()

        // 相似只用于给模型少量候选，不能仅因两个字相同而自动执行。
        fun related(text: String, options: List<String>, limit: Int): List<String> {
            val query = key(text).take(160)
            val terms = query.windowed(2).toSet() - setOf("打开","一下","帮我","请你","我的","我想","这个","那个","帮忙","记得","怎么","什么")
            return options.asSequence().filter { it.length in 2..60 && LabDialogue.safeText(it) && !forbidden.containsMatchIn(it) }
                .map { it to if (query.contains(it)) 1000 + it.length else it.windowed(2).count(terms::contains) }
                .filter { it.second > 0 }.sortedByDescending { it.second }.take(limit).map { it.first }.toList()
        }

        private val alias = Regex("""(?:记住[，, ]*)?以后我说(.{2,32}?)(?:[，, ]+|默认|你就|就是|就)(?:默认)?(?:你就|就是|就|帮我)?(.{2,48})""")
        private val keep = Regex("""(?:对[，, ]*|好的[，, ]*)?(?:请)?(?:记住|记下|保存)(?:刚才的?|这[个次条])?操作(?:[，, ]*(?:叫做|就叫|叫|为|名字是|命名为)(.{2,32}))?""")
        private val forget = Regex("(?:忘掉|忘记|删除记忆)(.{2,60})")
        sealed class Teaching {
            data class Save(val name: String?) : Teaching()
            data class Alias(val phrase: String,val target: String) : Teaching()
            data class Note(val text: String) : Teaching()
            data class Forget(val name: String) : Teaching()
            object ListItems : Teaching()
        }
        fun teaching(raw: String): Teaching? {
            val text = raw.trim().trimEnd('。','！','!')
            if (text.length !in 2..110 || text.any { it in "?？" }) return null
            if (text in setOf("记住了","你记住了","记住这个","记住刚才这个操作","记住这条路线","对就是这个你记住了"))
                return Teaching.Save(null)
            if (text in setOf("查看记忆","学会了什么","你记住了什么","我的记忆")) return Teaching.ListItems
            keep.matchEntire(text)?.let { return Teaching.Save(it.groupValues[1].ifBlank { null }) }
            forget.matchEntire(text)?.let { return Teaching.Forget(it.groupValues[1]) }
            alias.matchEntire(text)?.let { return Teaching.Alias(key(it.groupValues[1]),it.groupValues[2].trim()) }
            if (text.startsWith("记住") || text.startsWith("请记住"))
                return Teaching.Note(text.substringAfter("记住").trimStart(' ','，',','))
            return null
        }

        // 处理明确教学，不执行示范动作。任意原话绝不作为可执行脚本保存。
        fun taught(target: String, shortcuts: List<String>): LabTools.Call? {
            val words = key(target)
            if (!allowedPhrase(words)) return null
            LabTools.local(words)?.let { return it }
            val panel = LabPanel.request(words)
            if (panel?.target == LabPanel.RECORD) return LabTools.Call("screen_record")
            if (panel?.enable == true && panel.target != null) return LabTools.Call("panel",panel.target)
            val name = words.removePrefix("执行")
            if (name in shortcuts) return LabTools.Call("shortcut",name)
            LabTools.commands.entries.firstOrNull { it.value == words }?.let { return LabTools.Call(it.key).takeIf(::reusable) }
            if (words.startsWith("打开") && LabPolicy.canAsk(words) && LabNavigatorRules.navigationIntent(words))
                return LabTools.Call("navigate",words.drop(2)).takeIf(::reusable)
            return null
        }
    }
}

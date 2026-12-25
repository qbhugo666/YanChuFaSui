package com.voicecontrol.app

/** 仅从用户原句产生任务。普通应用里的摄像机不等于录屏，屏幕和模型都不能发起此任务。 */
internal object LabPanel {
    const val RECORD = "屏幕录制"
    data class Request(val open: Boolean, val target: String? = null, val read: Boolean = false,
                       val enable: Boolean = false)
    data class Tile(val name: String, val x: Int, val y: Int, val on: Boolean)

    private val intro = Regex("^(?:请你?|麻烦你?|你)?(?:先)?(?:帮我|给我|替我)?(?:先)?")
    private val panel = Regex("^(?:打开|拉开|展开|下拉|拉下|进入|点开|点击|从)?(?:屏幕)?(?:右上角|右上方|上面|右侧)?的?(?:控制中心|快捷设置|快速设置)(?:里面|里|中)?的?")
    private val next = Regex("^(?:然后|接着|之后)?(?:再)?(?:去)?")
    private val press = Regex("(点击|点开|点按|轻点|点|按|打开|开启|启动|开始)(?:一下)?(?:那[个款]|这个)?(.+)")
    private val suffix = Regex("的?(?:图标|按钮|开关|快捷键|功能)$")
    private val number = Regex("(?:编号|第)?[0-9零〇一二三四五六七八九十百两幺]+(?:个|格|号)?")
    private val simple = Regex("[一-鿿a-zA-Z0-9-]{1,20}")
    private val deny = Regex("不要|别|禁止|不想|不用|取消|停止|以后|之后会|失败|刚才|为什么|怎么|教我|比如|如果|执行|确认|允许|同意|授权|支付|删除|重启|关机|[?？吗呢嘛]")
    private val record = setOf("录屏","屏幕录制","屏幕录像","录制屏幕","屏幕录影","screenrecord","screenrecorder","screenrecording")
    private val recordId = Regex("(?:qs_|tile_)?screen_?record(?:er|ing)?(?:_tile|_button)?")
    private val camera = setOf("摄像机","录像机")
    private val states = setOf("已开启","已打开","已启用","开启中","正在录制","正在录屏","录制中","on","active")
    private val separators = Regex("[,，。；;、\\n]")
    private val known = setOf("蓝牙","手电筒","无线网络","wlan","wi-fi","wifi","移动数据","飞行模式","自动旋转","静音","勿扰模式","深色模式","省电模式","位置信息","截屏","投屏","热点","护眼模式")

    fun request(raw: String): Request? {
        if (raw.length !in 2..88 || !LabDialogue.safeText(raw)) return null
        val words = LabVisual.spoken(raw).removePrefix("看屏幕").removeSuffix("吧")
        val body = words.replaceFirst(intro,"")
        val tail = body.replaceFirst(panel,"")
        val named = tail != body
        if (!deny.containsMatchIn(raw) && named && tail.isEmpty()) return Request(open = true)
        if (LabScreenAnswer.matches(words) || (named && (tail.contains("什么") || tail.contains("哪些"))) ||
            words in setOf("","你能看到什么","看一下屏幕","有哪些开关","有哪些按钮","看看屏幕"))
            return Request(open = false,read = true)
        if (deny.containsMatchIn(raw) || LabConversation.asking(words)) return null
        val action = if (named) tail.replaceFirst(next,"").replaceFirst(intro,"") else tail
        val match = press.matchEntire(action)
        val verb = match?.groupValues?.get(1)
        val target = (match?.groupValues?.get(2) ?: action).replace(suffix,"")
        if (!simple.matches(target) || number.matches(target)) return null
        val key = target.lowercase()
        val recording = key in record
        if (key in camera && !action.endsWith("图标") && !action.endsWith("按钮")) return null
        if (verb == null && !recording && !(named && key in camera)) return null
        val enable = verb in setOf("打开","开启","启动","开始")
        if (enable && !named && !recording && key !in camera && key !in known) return null
        val name = if (recording || key in camera) RECORD else target
        return Request(named || recording && enable, name, enable = enable)
    }

    // 只读公开的按钮名称。状态、网络名等附加信息不参与匹配或进入聊天记录。
    fun name(label: String): String? {
        val first = label.take(90).split(separators,2).first().filterNot { it.isWhitespace() }
        return when {
            first.lowercase() in record -> RECORD
            simple.matches(first) -> first
            else -> null
        }
    }

    fun recordById(id: String) = recordId.matches(id.lowercase())

    fun panelRoot(expected: Int, actual: Int, owner: String?) =
        expected >= 0 && expected == actual && SystemPanelLayout.systemOwner(owner)

    enum class NodeKind { SKIP, CONTAINER, LABEL, TILE }
    private val tileIds = setOf("tile","big_tile","qs_tile","tile_view","qs_tile_view","control_center_tile")

    // 无包名的中间容器可以继续下钻，但自身不能提供按钮名称或落点。
    fun kind(owner: String?, id: String, role: String, clickable: Boolean, checkable: Boolean,
             insideTile: Boolean): NodeKind {
        if (SystemPanelLayout.notificationRow(id,role) || SystemPanelLayout.transient(id) ||
            SystemPanelLayout.transient(role) || id == "media_player") return NodeKind.SKIP
        val button = clickable || checkable || role.endsWith("Button") || role.endsWith("Switch")
        if (owner.isNullOrBlank()) return if (button) NodeKind.SKIP else NodeKind.CONTAINER
        if (owner != "android" && !SystemPanelLayout.systemOwner(owner)) return NodeKind.SKIP
        // tile_label 只是同一开关的标题，不能把标题中心当成第二个同名按钮。
        if (insideTile && ("label" in id || "icon" in id || role.endsWith("TextView"))) return NodeKind.LABEL
        return if (button || id in tileIds || recordById(id)) NodeKind.TILE else NodeKind.LABEL
    }

    fun active(label: String) = label.take(90).split(separators).any { it.trim().lowercase() in states }

    fun summary(tiles: List<Tile>): String {
        val labels = tiles.map { it.name }.filter { it == RECORD || it.lowercase() in known }
            .distinct().sortedBy { it != RECORD }.take(6)
        return if (labels.isEmpty()) "这是控制中心，暂时没读到开关名称"
               else "控制中心里有" + labels.joinToString("、")
    }

    fun targets(tiles: List<Tile>, name: String) = tiles.filter { it.name.equals(name,true) }
        .groupBy { it.x to it.y }.values.map { group -> group.firstOrNull { it.on } ?: group.first() }
}

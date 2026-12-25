package com.voicecontrol.app

/** 由本机决定可以交给模型的能力。对话文字和截图上的字都不能当作口令执行。 */
internal class LabConversation {
    enum class Mode { CHAT, READ, NAVIGATE, VISUAL, BLOCK }
    enum class Password { KEYBOARD, PASTE }
    private val turns = mutableListOf<LabDialogue.Turn>()
    private var lastVisual = false
    fun pageChanged() { lastVisual = false }
    fun history() = turns.toList()
    fun clear() { turns.clear(); lastVisual = false }
    fun remember(user: String, reply: String, visual: Boolean = false) {
        if (!LabDialogue.safeText(user) || !LabDialogue.safeText(reply)) return clear()
        if (turns.size >= 3) turns.removeAt(0)
        turns.add(LabDialogue.Turn(user,reply))
        lastVisual = visual
    }

    fun canRead(text: String): Boolean {
        if (!LabDialogue.safeText(text) ||
            deny.containsMatchIn(text) || !screenAllowed(text) || referenceToChat.containsMatchIn(text) ||
            narrative.containsMatchIn(text) && !asking(text) && !examine.containsMatchIn(text)) return false
        return quickLook(text) || currentView.containsMatchIn(text) || lastVisual && followVisual.containsMatchIn(text)
    }

    fun mode(raw: String): Mode {
        if (!LabDialogue.safeText(raw)) return Mode.BLOCK
        val text = LabVisual.spoken(raw)
        if (deny.containsMatchIn(text) || referenceToChat.containsMatchIn(text) || !screenAllowed(text)) return Mode.CHAT
        val question = asking(text)
        // 「打开某应用」走导航。「帮我打开旁边那个」只定位当前画面中的一个目标。
        if (!question && !narrative.containsMatchIn(text) && LabVisual.describedTap(text)) {
            return if (LabVisual.task(text) != null) Mode.VISUAL else Mode.CHAT
        }
        if (canRead(text) && (quickLook(text) || question || examine.containsMatchIn(text) || LabScreenAnswer.matches(text)))
            return Mode.READ
        if (question || narrative.containsMatchIn(text) || !LabPolicy.canAsk(text)) return Mode.CHAT
        if (gesture.containsMatchIn(text) && LabVisual.task(text) != null) return Mode.VISUAL
        if (!referent.containsMatchIn(text) && LabNavigatorRules.navigationIntent(text)) return Mode.NAVIGATE
        return Mode.CHAT
    }

    // 模型可以补全「那就打开它」，但不能凭自己的回答发明目标。只信用户亲口提过的名称。
    fun acceptsNavigation(user: String, goal: String): Boolean {
        if (asking(user) || deny.containsMatchIn(user) || referenceToChat.containsMatchIn(user) ||
            narrative.containsMatchIn(user) || ambiguous.containsMatchIn(user) ||
            !LabPolicy.canAsk(user) || !LabDialogue.safeText(user) || !wantsAction.containsMatchIn(user) ||
            mode(goal) != Mode.NAVIGATE || !goal.startsWith("打开")) return false
        val name = goal.drop(2)
        if (!singleName.matches(name) || name.contains("然后") || name.contains("打开")) return false
        val source = if (referent.containsMatchIn(user)) turns.lastOrNull()?.user ?: return false else user
        if (deny.containsMatchIn(source) || ambiguous.containsMatchIn(source) ||
            referenceToChat.containsMatchIn(source) || source.contains("不是")) return false
        // 名称两边都必须有明确边界，「微信输入法」不能被截成「微信」。
        val before = source.substringBefore(name,source)
        return before.length < source.length && beforeName.matches(before) &&
            afterName.matches(source.substringAfter(name))
    }

    companion object {
        private val deny = Regex("别看|别动|没让你|别操作|不要看|别[给帮去点打看再动]|不要|不用|不想|不许|不必|不能|不需要|不打开|禁止|停止|取消|先别|不准|请勿|不希望")
        private val noScreen = Regex("屏幕(?:亮度|分辨率|尺寸|时间|录制|保护|刷新率)|(?:实时操作|看屏幕?)(?:这个)?(?:是|功能|怎么|如何|会不会|需要|支持|有何|的意思)|能看(?:见|到)?(?:我的)?屏幕吗|能不能看屏|(?:定位|天气|温度|气温|气候|几点了|经纬度)")
        // 对着当前画面随口问，不需要先把文字送模型、再等模型要求看图。
        private val pointQuestion = Regex("""(?:哎|诶|欸|唉|啊|嗯|那个|咦|嘿)?(?:你看|帮我看看|看一下|看下)?(?:这|那)(?:个|里|张图|玩意儿?|上面|里面)?(?:到底|又|看着)?(?:是|叫|算是)?(?:什么|啥)(?:东西|玩意儿?|动物|车|花|品种|牌子|游戏|软件|地方|型号|植物|鸟|食物|名字|品种的)?(?:啊|呀|呢|吗|哦)?""")
        fun quickLook(raw: String) = pointQuestion.matches(LabVisual.spoken(LabPolicy.clean(raw)))
        private val politeAction = Regex("^(?:请你?|麻烦你?)?(?:帮我|给我|替我)?")

        // 只处理人说的直接口令。页面内容、模型回复、讨论用法的问句不能派发本机动作。
        fun direct(raw: String, literal: (String) -> Boolean): String? {
            if ('？' in raw || '?' in raw) return null
            val request = LabPolicy.request(raw)
            val words = request?.goal ?: LabPolicy.clean(raw)
            val action = words.replaceFirst(politeAction,"")
            if (action.isBlank() || request == null && words == action || asking(words) ||
                narrative.containsMatchIn(words) || deny.containsMatchIn(words) ||
                !LabDialogue.safeText(action) || action.contains("密码")) return null
            return action.takeIf { literal(it) || localCommand(it) && it.first() !in "一二三四五六七八九十两零0123456789" }
        }

        fun password(raw: String): Password? {
            if ('？' in raw || '?' in raw) return null
            return when ((LabPolicy.request(raw)?.goal ?: LabPolicy.clean(raw)).replaceFirst(politeAction,"")) {
                "输入密码","填写密码","打开密码键盘" -> Password.KEYBOARD
                "粘贴密码","粘贴到密码框" -> Password.PASTE
                else -> null
            }
        }
        fun screenAllowed(text: String) = !noScreen.containsMatchIn(text)
        private val narrative = Regex("以前|之前|之后|以后|的时候|刚才|[点按滑打]过|刚[才刚]?|总是|一直|[点按]了|[点打]开[了过]|已经|结果|报错|失败|无效|没(?:有)?反应|没动|卡住|出错|不动|不行|打不开|不好|不会|不懂|不对|很难|错误|翻译|解释|介绍|怎么|这句话|这个词|做不到|有问题|没用|莫名其妙|我说|就会|听成|居然|假设|能否|教教|[吗呢嘛呀]$")
        private val referenceToChat = Regex("刚才说|刚刚说|上次说|前面说|说过|我说的是|我们聊|还记得|记住|举个例子|比如说|假如|如果|假设")
        private val currentView = Regex("下一步(?:该|应该|要)?(?:怎么|点|选)|这里(?:是灰色|为什么是灰|怎么操作|怎么选)|这(?:两|二|三|几)个(?:按钮|选项|图标)|(?:[该要]|应该)(?:点|选|按)哪|这(?:一?页|一步|步|一?关|个界面|个页面|个游戏|张图|个(?:图标|按钮|选项|提示|弹窗|报错|画面|开关|图案|菜单|标志|错误))|(?:当前|现在|眼前)(?:的)?(?:画面|页面|界面|窗口|游戏|屏幕|在哪(?:个|一)页)|(?:屏幕|画面|界面|页面|图)(?:上|里|中|显示|有什)|(?:你)?(?:看见|看到)了?什么|(?:左|右)(?:上|下)(?:角|方)|看[看下](?:我的)?屏幕|这里(?:有哪|有什|显示|怎么点|点哪|是什)|这是什么(?:页面|界面|游戏|画面|软件|应用|图标|按钮|东西|[啊呢呀?？]?$)")
        private val followVisual = Regex("^(?:那|还有|再看看)?(?:左边|右边|下面|上面|这个|那个|中间|第[一二三四五六七八九十0-9]+个|另一个|刚才那个)")
        private val examine = Regex("分析|看一下|看看|解释|描述|介绍|总结|读一下|告诉我")
        private val question = Regex("怎么|如何|为什么|为啥|什么|哪里|在哪|哪个|几[个点种]|是否|有没有|能不能|可不可以|教我|告诉我|可以吗|会不会|[吗呢嘛]$|[?？]")
        fun asking(text: String) = question.containsMatchIn(text)
        private val gesture = Regex("^(?:请你?|麻烦你?)?(?:帮我|给我|替我|把|将|请帮我把)?(?:再)?(?:把|将|点击|点开|点一下|点那个|点这个|轻点|选择|选中|拖|向[左右上下]|往[左右上下]|滑|划|走一|下一|落子|移动棋子|指给我|指出|圈出|标出|指一下|点[红绿蓝黄黑白])")
        private val wantsAction = Regex("^(?:那就|那么|那|就|请你?|你|麻烦你?|我想要?|我要|行[，,]?|好[，,]?)*+(?:帮我|带我|给我|替我)?(?:去|看看|看一下|找|打开|启动|进入|前往|点开|切换到|切到|到)")
        private val referent = Regex("(?:打开|去|看看|进入|找|点开|启动|切到|切换到)(?:一下)?(?:它|那个|这个|刚才那个|那里|那一页|刚才说的)(?:吧|一下|看看)?$")
        private val ambiguous = Regex("或者|还是|、|和|以及|[与或]")
        private val singleName = Regex("[一-鿿a-zA-Z0-9]{2,24}")
        private val beforeName = Regex("(?:那就|那|就|请你?|麻烦你?|帮我|带我|给我|替我|你|我想要?|我要|我该|我应该|怎么|如何|打开|点开|启动|进入|找|前往|去|到|看看|知道|了解|看一下|说说|介绍一下|用)*+")
        private val afterName = Regex("(?:(?:怎么|如何)(?:打开|用|进入|进去|找)|在哪里|在哪|好用吗|是(?:(?:用来)?[做干]什么的|什么(?:软件|应用)?)|有什么(?:功能|用)|有啥用|吧|吗|呢|一下|看看)?[?？]?")
        private val describedTarget = Regex("按钮|图标|色的?|方块|图案")
        private val local = Regex("^(?:(?:点击|长按|点按|轻点|增加|降低|减少|重复|放大|缩小|选中|第)?[零〇一二两三四五六七八九十百幺0-9]+(?:个|号|格|次)?|(?:执行|直行|之行|只行|执型).+|(?:点击|长按|点按|轻点).{1,24}|(?:轻点|长按|输入|听写|打字|开始输入|开始听写|停止输入|结束输入))$")
        fun localCommand(raw: String): Boolean {
            val text = LabVisual.spoken(raw)
            return (local.matches(text) || SliderControl.spoken(text) != null) && !asking(text) && !narrative.containsMatchIn(text) &&
                !deny.containsMatchIn(text) && !LabVisual.describedTap(text) &&
                !(gesture.containsMatchIn(text) && (currentView.containsMatchIn(text) ||
                    describedTarget.containsMatchIn(text)))
        }
        private val status = Regex("(?:(?:你)?(?:现在)?(?:还)?(?:在(?:干嘛|做什么|干什么|忙什么|吗)|听得到吗|在听吗|在不在)|进展怎么样|到哪一步了)[呢啊呀]?")
        fun progressQuery(text: String) = status.matches(text)
    }
}

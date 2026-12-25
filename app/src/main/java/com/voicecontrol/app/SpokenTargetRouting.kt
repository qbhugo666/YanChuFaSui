package com.voicecontrol.app

import com.voicecontrol.app.SilentCommandRecovery.TextTapStatus

/** 先找用户说出的原字；确认不存在后，才让近音口令和应用名一起参与选择。 */
internal class SpokenTargetRouting(val appNames: List<String>) {
    companion object {
        private val protectedActions = setOf("exit_session", "lock_screen", "text_delete", "text_clear")

        // 只比较同一位置的声母或韵母，不能把「每个字都差一点」拼成一次近音。
        private val closePairs = listOf(
            "b" to "p", "d" to "t", "g" to "k", "j" to "q", "z" to "c", "zh" to "ch",
            "z" to "zh", "c" to "ch", "s" to "sh", "n" to "l",
            "an" to "ang", "en" to "eng", "in" to "ing", "ian" to "iang", "uan" to "uang",
        ).flatMap { (a, b) -> listOf(a to b, b to a) }.toSet()

        private fun commonConfusion(a: String, b: String): Boolean {
            val (ai, af) = CommandMatcher.splitInitial(a)
            val (bi, bf) = CommandMatcher.splitInitial(b)
            return (af == bf && (ai to bi) in closePairs) || (ai == bi && (af to bf) in closePairs)
        }

        fun alignsWith(word: String, target: String): Boolean =
            Pronunciation(word).compare(Pronunciation(target)) >= Fit.CLOSE

        val standard = SpokenTargetRouting(listOf(
            "抖音", "微信", "支付宝", "淘宝", "京东", "微博", "小红书", "知乎",
            "哔哩哔哩", "百度", "美团", "快手", "钉钉", "飞书", "拼多多", "闲鱼",
            "今日头条", "夸克", "高德地图", "酷狗音乐", "爱奇艺", "优酷",
            "腾讯视频", "滴滴出行", "饿了么", "携程旅行", "豆瓣", "贴吧",
            "喜马拉雅", "网易云音乐", "西瓜视频", "番茄小说"
        ))
    }

    data class Result(
        val target: String,
        val status: TextTapStatus,
        val fallback: CommandMatcher.StrictOutcome? = null,
    )

    fun resolve(
        text: String,
        plan: CommandRouting.Decision.TapText,
        matcher: CommandMatcher,
        tap: (String) -> TextTapStatus,
    ): Result {
        val literal = Result(plan.target, tap(plan.target))
        // 原字优先。找到了但没点成、窗口不完整、用户点名时，都不能改猜另一个动作。
        if (literal.status != TextTapStatus.NOT_FOUND || plan.target in appNames) return literal
        val repeated = CommandRouting.repeatedName(text) ?: CommandRouting.repeatedName(plan.target)
        if (repeated != null && repeated != plan.target) {
            val once = Result(repeated, tap(repeated))
            if (once.status != TextTapStatus.NOT_FOUND || repeated in appNames) return once
        }
        if (CommandRouting.isExplicitTextTap(text)) return literal
        val fuzzy = matcher.matchFuzzyDetailed(text)
        // 必须完整说到屏幕，且前两音对应双击。裸说「关机」或「装机」不代点。
        // 不把「屏幕」放进双向包含的命令词表，保留原字、编号和自定义口令优先。
        if (text.length == 4 && text.endsWith("屏幕") && fuzzy.match?.let(matcher::isCustomMatch) != true) {
            val sound = pinyinOf(text.take(2))
            // 「双机屏幕」整句同音，旧匹配器仅凭「屏幕」给主屏幕和双击打了相同的分数。
            val complete = sound == "shuang ji" || !fuzzy.ambiguous && sound in setOf("zhuang ji", "zhuan ji")
            val doubleTap = matcher.literal("双击")?.takeIf { it.action == "double_tap" && !matcher.isCustomMatch(it) }
            if (complete && doubleTap != null) return literal.copy(
                fallback = CommandMatcher.StrictOutcome(doubleTap.copy(method = "pinyin_fuzzy"), false))
        }
        // 同音词后面仍有内容（如「长安寺」），不能丢掉尾字进入长按待命。
        if (text.length > 2 && fuzzy.match?.action == "long_press" && !matcher.isCustomMatch(fuzzy.match) &&
            SpokenNumber.soundsLikeHold(text.take(2))) return literal
        val original = literal.copy(fallback = fuzzy)
        if (NumberSuffixRecovery.parseNumber(text) != null) return original
        val folded = CommandMatcher.collapseDoubled(plan.target)
        val full = Pronunciation(plan.target)
        // 一些应用本身就是叠词。完整同音的应用名比“用户连说了两次”的推断更可靠。
        val heard = if (folded != plan.target &&
            appsByLength[full.sounds.size].orEmpty().none { it.sounds == full.sounds }
        ) Pronunciation(folded) else full
        if (heard.sounds.size < 2) return original

        val candidates = mutableListOf<Candidate>()
        for (app in appsByLength[heard.sounds.size].orEmpty()) {
            val fit = heard.compare(app)
            if (fit >= Fit.CLOSE) candidates += Candidate(app.word, fit, null)
        }
        // 只重排原本就符合口令阈值的候选。保留用户绑定、已停用词和旧版的长句容错。
        val commands = if (fuzzy.ambiguous) fuzzy.tiedWords.mapNotNull { alias ->
            matcher.matchExact(alias)?.copy(method = "pinyin_fuzzy")
        } else listOfNotNull(fuzzy.match)
        for (match in commands) {
            val target = Pronunciation(match.matchedWord)
            val fit = heard.compare(target)
            if (fit >= Fit.CLOSE) {
                candidates += Candidate(target.word, fit, match)
            }
        }
        if (candidates.isEmpty()) {
            // 旧规则还允许跳过音节，或每个字只对一半。此处只检查这些较弱的猜测。
            val match = fuzzy.match ?: return original
            if (matcher.isCustomMatch(match) || match.action == "exit_session" ||
                match.action == "lock_screen") return original
            val target = Pronunciation(match.matchedWord)
            val sameSounds = heard.sounds.indices.count { heard.sounds[it] == target.sounds.getOrNull(it) }
            // 保留「反围 → 返回」这类已验证的导航容错。普通短词不能靠两个半音触发。
            if (match.action in NavigationIntentGuard.ACTIONS && sameSounds > 0) return original
            // 两音节的候选已未通过常见声韵混淆检查。只共享一个字不能证明动作，
            // 例如「清图」同时像清除和截图，「播说」也不像完整的播放。
            if (heard.sounds.size == 2) {
                // 已有录音中短词容易丢起音。结尾须完整相同，首音至少对上声母或韵母。
                // 「撞击→双击」「会格→退格」可以保留，「跟图→截图」首音相差太远。
                if (target.sounds.size != 2 || heard.sharedLetters(target.word) == 0 ||
                    heard.sounds.last() != target.sounds.last() ||
                    CommandMatcher.syllableCost(heard.sounds.first(), target.sounds.first()) > .5) return literal
            }
            // 长句没听对一个原字时，至少两音对位或末尾两音完整相同。
            if (heard.word.none { it in target.word } && sameSounds < 2 &&
                heard.sounds.takeLast(2) != target.sounds.takeLast(2)) return literal
            return original
        }

        // 发音同样近时看对位原字。相同动作的不同说法只算一次，跨动作平手不按词表顺序选。
        val bestFit = candidates.maxOf { it.fit }
        val best = candidates.filter { it.fit == bestFit }
        val letters = best.maxOf { heard.sharedLetters(it.word) }
        val winners = best.filter { heard.sharedLetters(it.word) == letters }
            .distinctBy { it.command?.action?.let { action -> "cmd:$action" } ?: "app:${it.word}" }
        val winner = winners.singleOrNull() ?: return literal.copy(
            fallback = CommandMatcher.StrictOutcome(null, true, winners.map { it.word }))
        val command = winner.command
        if (command != null) {
            // 不借消歧新增退出、锁屏、删除等操作。
            if (fuzzy.ambiguous && command.action in protectedActions) return original
            return literal.copy(fallback = CommandMatcher.StrictOutcome(command, false))
        }
        // 仅此时才允许点应用。即使未安装、被遮挡或派发失败，也不补发另一个动作。
        return Result(winner.word, tap(winner.word))
    }

    private val appsByLength = appNames.distinct().map(::Pronunciation).groupBy { it.sounds.size }
    private data class Candidate(val word: String, val fit: Fit, val command: CommandMatcher.Match?)
    private enum class Fit { NONE, CLOSE, SAME }

    private class Pronunciation(val word: String) {
        val sounds = pinyinOf(word).split(' ').filter { it.isNotEmpty() }

        fun sharedLetters(other: String): Int =
            word.indices.count { it < other.length && word[it] == other[it] }

        fun compare(other: Pronunciation): Fit {
            if (sounds.size != other.sounds.size) return Fit.NONE
            var fit = Fit.SAME
            for (i in sounds.indices) {
                val a = sounds[i]
                val b = other.sounds[i]
                if (a == b) continue
                if (fit == Fit.CLOSE || !commonConfusion(a, b)) return Fit.NONE
                fit = Fit.CLOSE
            }
            return fit
        }
    }
}

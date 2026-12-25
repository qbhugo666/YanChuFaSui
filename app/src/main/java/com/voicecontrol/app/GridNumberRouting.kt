package com.voicecontrol.app

import com.voicecontrol.app.CommandRouting.Decision

/** 仅在网格显示时解释整句。序号选区，带动作的口令才操作格子。 */
internal object GridNumberRouting {
    private const val NUMBER = """[0-9零一二两三四五六七八九十百]"""
    private val bare = Regex("""$NUMBER{1,5}""")
    private val geSounds = setOf("哥", "歌", "各")
    private val cell = Regex("""(点击|轻点|单击|点|长按|按住|缩放到?|放大到?)?(?:网格|格子)?(第)?($NUMBER{1,5})(格子?|个|号|哥|歌|各)?""")
    private val fragment = Regex("""(?:第|点击|点|单击|长按|按住|网格|格子)第?$NUMBER|^$NUMBER+(?:个|格)""")
    private val negativeTap = Regex("""(?:别|不要|不想|不能|不用)(?:轻点|清点|经点|经典|点击|单击|长按|按住)(?:屏幕)?""")

    // 「点击111」超出范围，绝不能把阿拉伯数字当作重复起音折成「点击1」。
    private fun parseNumber(digits: String) = digits.toIntOrNull() ?: DigitParser.parseBareNumber(digits)

    fun plan(text: String, count: Int, matcher: CommandMatcher): Decision? {
        // 2026-12-16，真机同一句先后转写成「第二格」「第二个」。绝不把后者交给页面编号。
        val raw = text.filterNot(Char::isWhitespace).trim('，', '。', '！', '？', ',', '.', '!', '?')
        val phrase = if (raw.all { it in '0'..'9' }) raw else CommandMatcher.collapseDoubled(raw)
        val normalized = DigitParser.normalizeDigitHomophones(phrase)
        val match = cell.matchEntire(normalized)
        if (match == null) {
            // 「不要点第二个」等残句不能再从中截出点击，也不交给模糊匹配。
            return if (fragment.containsMatchIn(phrase) || negativeTap.matches(phrase)) Decision.IgnoreGridNumber else null
        }
        val (verb, ordinal, digits, unit) = match.destructured
        if (unit in geSounds && ordinal.isEmpty()) return null
        if (digits == normalized) {
            return extractLooseNumber(phrase, true, matcher)?.let { Decision.GridZoom(it) }
        }
        val number = parseNumber(digits) ?: return Decision.IgnoreGridNumber
        return when (verb) {
            "长按", "按住" -> Decision.GridLongPress(number)
            "点击", "轻点", "单击", "点" -> {
                val target = CommandRouting.resolveTapNumber(phrase.dropLast(unit.length), number, count)
                if (target.ambiguous) Decision.Ambiguous(
                    listOf("点击${target.original}", "点击${target.number}"), target.original, target.number, count)
                else Decision.GridTapCell(target.number, target.restored)
            }
            else -> Decision.GridZoom(number)
        }
    }

    fun extractLooseNumber(text: String, gridShowing: Boolean, matcher: CommandMatcher): Int? {
        if (!gridShowing || matcher.matchStrict(text) != null) return null
        val normalized = DigitParser.normalizeDigitHomophones(text.trim())
        return if (bare.matches(normalized)) parseNumber(normalized) else null
    }

    // 2026-12-16，轻声「别点击第二个」有时漏首字。只对本来就要点按的网格口令做交叉核对。
    // 第二遍只可否决，不能把选格变成点按、改变格号或再执行一次。
    fun pressToCheck(text: String, grid: VoiceGrid.Page?, matcher: CommandMatcher): Decision? {
        if (grid == null || text.length !in 2..16 || "退出" in text || "继续" in text) return null
        val press = plan(text, grid.shape.count, matcher)
        return press.takeIf { it is Decision.GridTapCell || it is Decision.GridLongPress }
    }

    fun conflicts(press: Decision, review: String?, grid: VoiceGrid.Page, matcher: CommandMatcher): Boolean {
        if (review.isNullOrBlank()) return false
        val other = plan(review, grid.shape.count, matcher)
        if (press is Decision.GridTapCell && other is Decision.GridTapCell) return press.cell != other.cell
        return press != other
    }

    /** 解码时切走了网格，不能让旧序号点中页面编号，也不能把中心点击移到别处。 */
    fun staleTarget(text: String, heard: VoiceGrid.Page?, current: VoiceGrid.Page?, matcher: CommandMatcher): Boolean {
        if (heard === current || "退出" in text || "继续" in text) return false
        val page = heard ?: current ?: return false
        val number = plan(text, page.shape.count, matcher)
        // 连续报格可以跟着上一次细分走，点按必须以说话时的区域为准。
        if (number is Decision.GridZoom && current != null && current.previous === heard && heard != null) return false
        if (number != null || text == "点击屏幕") return true
        val match = matcher.matchStrict(text) ?: matcher.matchFuzzy(text)
        return match?.action == "tap" || match?.action == "double_tap" || match?.action?.startsWith("grid_tap_") == true
    }
}

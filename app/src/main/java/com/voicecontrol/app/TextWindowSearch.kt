package com.voicecontrol.app

internal object TextWindowSearch {
    class Name(val spoken: String) {
        // 中文按钮常在字间加图标。保留字母、数字；纯符号和外文名称仍可照原样点读。
        private val key = spoken.takeIf { it.codePoints().anyMatch(Character::isIdeographic) }
            ?.let { value -> buildString {
                value.codePoints().filter(Character::isLetterOrDigit).forEach { appendCodePoint(it) }
            } }

        fun matches(text: CharSequence?, description: CharSequence?): Boolean {
            val label = text?.toString()?.trim().orEmpty()
            if (label.isEmpty()) return matchesLabel(description?.toString()?.trim().orEmpty())
            if (matchesLabel(label)) return true
            // 有可读文字时，它就是屏幕上要喊的名字；纯图标才使用其无障碍说明。
            return !description.isNullOrBlank() && label.codePoints().noneMatch(Character::isLetterOrDigit) &&
                matchesLabel(description.toString().trim())
        }

        private fun matchesLabel(value: String): Boolean {
            if (value.isEmpty()) return false
            if (value == spoken) return true
            val expected = key ?: return false
            var offset = 0
            var matched = 0
            while (offset < value.length) {
                val cp = value.codePointAt(offset)
                offset += Character.charCount(cp)
                if (!Character.isLetterOrDigit(cp)) continue
                if (matched == expected.length || cp != expected.codePointAt(matched)) return false
                matched += Character.charCount(cp)
            }
            return matched == expected.length
        }

        fun matchesResource(id: String?): Boolean {
            val entry = id?.substringAfter(":id/", "")?.takeIf { it.isNotEmpty() } ?: return false
            val words = camelBoundary.replace(entry, " ").lowercase(java.util.Locale.ROOT)
                .split(separators).dropWhile { it in decorations }.dropLastWhile { it in decorations }
            val meaning = words.joinToString(" ")
            if (meaning.isBlank()) return false
            return spoken in translations[meaning].orEmpty() ||
                (meaning.any { Character.isIdeographic(it.code) } && matchesLabel(meaning)) ||
                (meaning in translations && meaning.equals(spoken, ignoreCase = true))
        }

        companion object {
            private val camelBoundary = Regex("(?<=[a-z0-9])(?=[A-Z])")
            private val separators = Regex("[_\\s-]+")
            private val decorations = setOf("btn", "button", "iv", "tv", "img", "image", "icon", "arrow", "view")
            private val translations = mapOf(
                "next" to setOf("下一个", "下一条"), "previous" to setOf("上一个", "上一条"),
                "prev" to setOf("上一个", "上一条"),
                "next answer" to setOf("下一个", "下一条", "下一个回答", "下一条回答"),
                "previous answer" to setOf("上一个", "上一条", "上一个回答", "上一条回答"),
                "next item" to setOf("下一个", "下一条"), "previous item" to setOf("上一个", "上一条"),
                "expand" to setOf("展开"), "expand text" to setOf("展开全文"),
                "read more" to setOf("阅读全文", "阅读更多"), "collapse" to setOf("收起"),
                "search" to setOf("搜索"), "close" to setOf("关闭"), "back" to setOf("返回")
            )
        }

        // 系统查词只接受连续文本。查首字也能读到「评·论」，返回的全名仍需核对。
        val query: String = key?.let { String(Character.toChars(it.codePointAt(0))) } ?: spoken
    }

    data class Hit<T>(val target: T, val number: Int?, val top: Int, val left: Int)
    data class Matches<T>(val hit: Hit<T>? = null, val sawName: Boolean = false, val complete: Boolean = true)
    data class Result<T>(val target: T?, val missing: Boolean)

    fun <T> first(hits: Iterable<Hit<T>>): Hit<T>? = hits.minWithOrNull(
        compareBy({ it.number ?: Int.MAX_VALUE }, { it.top }, { it.left })
    )

    fun <T> select(windows: Sequence<Matches<T>>, numbersShowing: Boolean): Result<T> {
        var best: Hit<T>? = null
        var sawName = false
        for (window in windows) {
            if (!window.complete) return Result(best?.target, false)
            sawName = sawName || window.sawName
            val hit = window.hit ?: continue
            if (!numbersShowing || hit.number == 1) return Result(hit.target, false)
            // 仅用真实编号跨窗口比较。没有编号时优先最上层窗口。
            if (best == null || (hit.number ?: Int.MAX_VALUE) < (best.number ?: Int.MAX_VALUE)) best = hit
        }
        return Result(best?.target, best == null && !sawName)
    }
}

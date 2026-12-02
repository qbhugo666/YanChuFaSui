package com.voicecontrol.app

import java.util.Locale

/** 听写落笔前，只替换已知错写；同音可能成句时由同一分句的上下文决定。 */
internal class DictationTerms private constructor(
    private val replacements: Map<String, Rule>,
    vocabulary: Set<String>,
) {
    private data class Rule(val term: String, val cues: List<String>)
    private val protectedWords = replacements.keys.associateWith { alias ->
        if (alias.first().isLatinWordCharacter()) emptyList()
        else vocabulary.filter { it.length > alias.length && alias in it }
    }
    private val pattern = replacements.keys.takeIf { it.isNotEmpty() }
        ?.sortedByDescending { it.length }
        ?.joinToString("|") { alias ->
            val leftBoundary = if (alias.first().isLatinWordCharacter()) "(?<![a-z0-9_@./-])" else ""
            val rightBoundary = if (alias.last().isLatinWordCharacter()) "(?![a-z0-9_@/]|[.-][a-z0-9_])" else ""
            leftBoundary + Regex.escape(alias) + rightBoundary
        }?.toRegex(RegexOption.IGNORE_CASE)

    fun correct(text: String, personalWords: List<String> = emptyList()): String {
        val searchText = text.lowercase(Locale.ROOT)
        return pattern?.replace(text) { match ->
            val key = match.value.lowercase(Locale.ROOT)
            val rule = replacements[key] ?: return@replace match.value
            if (overlaps(text, match.range, personalWords) ||
                (searchText.length == text.length && overlaps(searchText, match.range, protectedWords.getValue(key))) ||
                !hasCue(text, match.range, rule.cues)) match.value else rule.term
        } ?: text
    }

    private fun overlaps(text: String, range: IntRange, words: List<String>): Boolean = words.any { word ->
        word.isNotEmpty() && text.indexOf(word, (range.first - word.length + 1).coerceAtLeast(0)) in 0..range.last
    }

    private fun hasCue(text: String, range: IntRange, cues: List<String>): Boolean {
        if (cues.isEmpty()) return true
        val before = text.substring((range.first - 24).coerceAtLeast(0), range.first)
            .substringAfterLastClauseBreak()
        val after = text.substring(range.last + 1, (range.last + 25).coerceAtMost(text.length))
            .takeWhile { it !in CLAUSE_BREAKS }
        return cues.any { it in before || it in after }
    }

    private fun String.substringAfterLastClauseBreak(): String =
        substring(indexOfLast { it in CLAUSE_BREAKS } + 1)

    private fun Char.isLatinWordCharacter(): Boolean = this in 'a'..'z' || this in '0'..'9'

    companion object {
        private const val CHINESE_CHARACTERS = "\\u3400-\\u9fff，。！？；：、"
        private const val CLAUSE_BREAKS = "，。！？；、,!?;\n\r"
        private val chineseSpacing = Regex("(?<=[$CHINESE_CHARACTERS])[ \\t]+(?=[$CHINESE_CHARACTERS])")

        fun preserveWordSpacing(rawText: String): String = chineseSpacing.replace(rawText.trim(), "")

        fun fromLines(lines: Sequence<String>): DictationTerms {
            val entries = linkedMapOf<String, Rule>()
            val vocabulary = mutableSetOf<String>()
            for (line in lines) {
                if (line.isBlank() || line.trimStart().startsWith('#')) continue
                val fields = line.split('\t')
                if (fields.size == 1) {
                    require(line.length in 2..48 && vocabulary.size < 5000)
                    vocabulary.add(line.lowercase(Locale.ROOT))
                    continue
                }
                require(fields.size in 2..3)
                val alias = fields[0].trim().lowercase(Locale.ROOT)
                val term = fields[1].trim()
                val cues = fields.getOrNull(2)?.split('|').orEmpty()
                require(alias.length in 2..48 && term.length in 2..48)
                require(cues.size <= 12 && cues.all { it.length in 2..24 })
                require(entries.size < 512 && alias !in entries)
                entries[alias] = Rule(term, cues)
            }
            return DictationTerms(entries, vocabulary)
        }
    }
}

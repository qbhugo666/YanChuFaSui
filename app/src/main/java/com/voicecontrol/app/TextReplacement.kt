package com.voicecontrol.app

internal object TextReplacement {
    sealed interface Result {
        data class Change(val range: IntRange, val replacement: String) : Result
        data object Missing : Result
        data object Ambiguous : Result
        data object UnclearCharacter : Result
    }

    private data class Example(val word: String, val spokenCharacter: String) {
        fun resolve(allowSoundMatch: Boolean): String? {
            if (spokenCharacter in word) return spokenCharacter
            if (!allowSoundMatch) return null
            val pronunciation = pinyinOf(spokenCharacter)
            val candidates = word.codePoints().distinct().toArray().map { String(Character.toChars(it)) }
            val sameSound = candidates.filter { pinyinOf(it) == pronunciation }
            if (sameSound.isNotEmpty()) return sameSound.singleOrNull()
            // 2026-11-25 合成语音回放：「你们的们」被识别成「你们的吻」。
            // 只有另一边也能明确指字时，才允许在给定词内选唯一的近音字。
            return candidates.singleOrNull {
                CommandMatcher.syllableCost(pinyinOf(it), pronunciation) <= 0.5
            }
        }
    }

    private fun example(field: String): Example? {
        if (field.length < 4) return null
        val split = field.offsetByCodePoints(field.length, -1) - 1
        if (split < 2 || field[split] != '的') return null
        val word = field.substring(0, split)
        val character = field.substring(split + 1)
        if (word.codePointCount(0, word.length) !in 2..10 ||
            character.codePointCount(0, character.length) != 1 ||
            !Character.isIdeographic(character.codePointAt(0)) ||
            !word.codePoints().allMatch(Character::isIdeographic)) return null
        return Example(word, character)
    }

    fun isValidField(field: String): Boolean = field.length in 1..10 || example(field) != null

    fun resolve(text: String, find: String, replacement: String, cursor: Int?): Result {
        val source = example(find)
        val target = example(replacement)
        val sourceExact = source?.resolve(allowSoundMatch = false)
        val targetExact = target?.resolve(allowSoundMatch = false)
        val newCharacter = targetExact ?: target?.resolve(allowSoundMatch = sourceExact != null)
        val oldCharacter = sourceExact ?: source?.resolve(allowSoundMatch = targetExact != null)

        if (oldCharacter == null && newCharacter == null) {
            val range = CommandMatcher.findFuzzyRange(text, find) ?: return Result.Missing
            return Result.Change(range, replacement)
        }
        if (target != null && newCharacter == null) return Result.UnclearCharacter
        if (source != null && oldCharacter == null && find !in text) return Result.UnclearCharacter

        val starts = if (source != null && oldCharacter != null) {
            val inWord = occurrences(source.word, oldCharacter).toList()
            occurrences(text, source.word).flatMap { start -> inWord.asSequence().map { start + it } }
        } else {
            occurrences(text, find)
        }
        val length = oldCharacter?.length ?: find.length
        val ranges = starts.map { it until it + length }.distinct().iterator()
        if (!ranges.hasNext()) return Result.Missing
        var closest = ranges.next()
        if (!ranges.hasNext()) return Result.Change(closest, newCharacter ?: replacement)
        if (cursor == null) return Result.Ambiguous

        fun distance(range: IntRange) = when {
            cursor < range.first -> range.first - cursor
            cursor > range.last + 1 -> cursor - range.last - 1
            else -> 0
        }
        var tied = false
        while (ranges.hasNext()) {
            val next = ranges.next()
            val comparison = distance(next).compareTo(distance(closest))
            if (comparison < 0) {
                closest = next
                tied = false
            } else if (comparison == 0) {
                tied = true
            }
        }
        return if (tied) Result.Ambiguous else Result.Change(closest, newCharacter ?: replacement)
    }

    private fun occurrences(text: String, term: String): Sequence<Int> = sequence {
        var index = text.indexOf(term)
        while (index in text.indices) {
            yield(index)
            index = text.indexOf(term, index + 1)
        }
    }
}

package com.voicecontrol.app

internal object TextReplacement {
    sealed interface Result {
        data class Change(val range: IntRange, val replacement: String) : Result
        data object Missing : Result
        data object Ambiguous : Result
        data object UnclearCharacter : Result
    }

    private data class Example(val word: String, val spokenCharacter: String) {
        fun resolve(allowNearSound: Boolean): String? {
            if (spokenCharacter in word) return spokenCharacter
            val pronunciation = pinyinOf(spokenCharacter)
            val candidates = word.codePoints().distinct().toArray().map { String(Character.toChars(it)) }
            val sameSound = candidates.filter { pinyinOf(it) == pronunciation }
            if (sameSound.isNotEmpty()) return sameSound.singleOrNull()
            if (!allowNearSound) return null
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

    fun resolve(text: String, find: String, replacement: String, cursor: Int?,
                correct: (String) -> String = { it }): Result {
        val source = example(find)
        val target = example(replacement)
        if (text.isEmpty() || find.isEmpty() || replacement.isEmpty()) return Result.Missing
        // 两端分别指字。「发炎的严」在词内只有一个同音字，前半句不必也用组词。
        // 仅仅近音时，仍要求另一端明确指字，避免「朋友的书」之类的句子被拆掉。
        val sourceHint = source?.resolve(allowNearSound = false)
        // 改整个词时，「不合适的事」是原句，不能凭「适/事」同音缩成一个「适」。
        val targetHint = target?.takeIf {
            sourceHint != null || find.codePointCount(0, find.length) == 1 || it.spokenCharacter in it.word
        }?.resolve(allowNearSound = false)
        val oldCharacter = sourceHint ?: source?.takeIf { targetHint != null }?.resolve(allowNearSound = true)
        val newCharacter = targetHint ?: target?.takeIf { sourceHint != null }?.resolve(allowNearSound = true)
        if (oldCharacter != null && target != null && newCharacter == null) return Result.UnclearCharacter
        if (source != null && oldCharacter == null && find !in text) return Result.UnclearCharacter

        val term = oldCharacter ?: find
        val value = newCharacter ?: replacement
        val length = term.length
        fun change(range: IntRange): Result {
            val original = text.substring(range)
            // 例如目标被听成「发言的严」。仅在指字矛盾或原字未变时，查原字两侧的已知错词。
            // 候选必须同音，且只允许改变指定的这一个字。明确的「发言的言」优先。
            if (target != null && newCharacter != null && length == 1 && value.length == 1 &&
                (target.spokenCharacter != value || original == value)) {
                val start = maxOf(0, range.first - 1)
                val fragment = text.substring(start, minOf(range.last + 2, text.length))
                val index = range.first - start
                val candidate = correct(fragment)
                if (candidate.length == fragment.length && candidate[index] != fragment[index] &&
                    fragment.removeRange(index, index + 1) == candidate.removeRange(index, index + 1) &&
                    pinyinOf(candidate[index].toString()) == pinyinOf(value))
                    return Result.Change(range, candidate[index].toString())
            }
            return if (original == value) Result.UnclearCharacter else Result.Change(range, value)
        }
        val starts = when {
            source != null && oldCharacter != null && source.word in text -> {
                val inWord = occurrences(source.word, oldCharacter).toList()
                occurrences(text, source.word).flatMap { start -> inWord.asSequence().map { start + it } }
            }
            source != null && oldCharacter != null -> {
                // 「严肃的严」里的「严肃」只是在举例。原词不在时，只改光标旁唯一的那个字，
                // 不从整篇文字里挑一个同音字，也不在多个相同的字里猜。
                // 两端都被写成「炎」时，词内其余文字仍能指向「严症」的第一个字。
                if (sourceHint != null && sourceHint == value) {
                    val index = occurrences(source.word, sourceHint).singleOrNull() ?: return Result.Ambiguous
                    val candidates = matchingSounds(text, source.word).map { it + index }
                        .filter { !text.startsWith(value, it) }.take(2).toList()
                    if (candidates.size > 1) return Result.Ambiguous
                    candidates.singleOrNull()?.let { return change(it until it + length) }
                }
                if (sourceHint == null || cursor == null || oldCharacter !in text) return Result.Missing
                val pos = occurrences(text, oldCharacter).singleOrNull() ?: return Result.Ambiguous
                if (cursor - pos - length !in 0..1) return Result.Missing
                sequenceOf(pos)
            }
            term in text -> occurrences(text, term)
            // 「把盐改成消炎的盐」中第一个字也可能听错。只允许光标前两字内唯一同音，
            // 且后半句必须已用组词指明同一读音。普通单字替换仍要求精确命中。
            length == 1 && targetHint != null && cursor != null && cursor in 1..text.length &&
                term[0] in '一'..'龥' && pinyinOf(term) == pinyinOf(targetHint) -> {
                val sound = pinyinOf(term)
                val near = (maxOf(0, cursor - 2) until cursor)
                    .filter { text[it] in '一'..'龥' && pinyinOf(text[it].toString()) == sound }
                if (near.size > 1) return Result.Ambiguous
                near.asSequence()
            }
            else -> matchingSounds(text, term)
        }
        val ranges = starts.map { it until it + length }.distinct().iterator()
        if (!ranges.hasNext()) return Result.Missing
        var closest = ranges.next()
        if (!ranges.hasNext()) return change(closest)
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
        return if (tied) Result.Ambiguous else change(closest)
    }

    // 原文与口述相差一个同音字时（如「不错 / 不措」），保留其它字作定位依据。
    // 单字、仅声母相同、数字和英文都不做模糊替换。
    private fun matchingSounds(text: String, term: String): Sequence<Int> = sequence {
        if (term.length < 2 || term.any { it !in '一'..'龥' }) return@sequence
        val pronunciations = mutableMapOf<Char, String>()
        fun sound(c: Char) = pronunciations.getOrPut(c) { pinyinOf(c.toString()) }
        for (start in 0..text.length - term.length) {
            var difference = -1
            for (i in term.indices) {
                if (text[start + i] == term[i]) continue
                if (difference >= 0) { difference = -1; break }
                difference = i
            }
            if (difference >= 0 && sound(text[start + difference]) == sound(term[difference])) yield(start)
        }
    }

    private fun occurrences(text: String, term: String): Sequence<Int> = sequence {
        var index = text.indexOf(term)
        while (index in text.indices) {
            yield(index)
            index = text.indexOf(term, index + 1)
        }
    }
}

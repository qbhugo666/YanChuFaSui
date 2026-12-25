package com.voicecontrol.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class TextEditingTest {
    private val matcher = CommandMatcher.fromJson(File("src/main/assets/commands.json").readText())
    private val screen = CommandRouting.UtteranceContext(
        gridShowing = false, labelsVisible = true, lastActionPresent = true, visibleLabelCount = 70,
    )

    private fun command(text: String) = CommandRouting.planCommand(text, screen, matcher)
    private fun assertEdit(text: String, edit: CommandRouting.Decision.TextEdit) {
        assertEquals(text, edit, command(text))
        assertEquals(
            text, CommandRouting.DictationContentDecision.ApplyTextEdit(edit),
            CommandRouting.planDictationContent(text),
        )
    }

    @Test fun oneBoundedEditForTheWholeSpokenCount() {
        for (n in 1..50) assertEdit("删除${n}个", CommandRouting.Decision.DeleteCharacters(n))
        for (s in listOf("删除五个", "删五个字", "删除 ５ 个字符。", "删掉5字", "删除五次"))
            assertEdit(s, CommandRouting.Decision.DeleteCharacters(5))
        assertEdit("删除六个", CommandRouting.Decision.DeleteCharacters(6))
        assertEdit("删五十个字", CommandRouting.Decision.DeleteCharacters(50))
        for (s in listOf("删除0个", "删除五十一个", "删六百个字", "删除一二个", "删除负2个", "删除1.5个"))
            assertEdit(s, CommandRouting.Decision.InvalidDeletion)
        for (s in listOf("天空", "今天的天空", "删除五个文件", "我想删除五个字", "不要删六个", "删除五个吗", "删除五个？")) {
            assertEquals(s, CommandRouting.DictationContentDecision.InsertText(s), CommandRouting.planDictationContent(s))
            assertEquals(s, null, CommandRouting.planTextEdit(s))
        }
        assertEquals(CommandRouting.DictationContentDecision.EditInDictation("清空"),
            CommandRouting.planDictationContent("清空。"))
        assertEquals("text_clear", (command("清空") as CommandRouting.Decision.DispatchCommand).action)
        assertEquals("text_delete", (command("删除") as CommandRouting.Decision.DispatchCommand).action)
    }

    @Test fun countingStartsAtTheCursorWithoutSplittingCharactersOrEatingTheRest() {
        val text = "留下甲乙丙丁戊这里"
        val start = requireNotNull(CursorExecutionGuard.deletionStart(text, 7, 5))
        assertEquals("留下这里", text.removeRange(start, 7))
        assertEquals(0, CursorExecutionGuard.deletionStart("一二三四五六", 6, 6))
        val combined = "甲\uD83D\uDE42e\u0301乙"
        assertEquals(1, CursorExecutionGuard.deletionStart(combined, 5, 2))
        for (position in listOf(-1, 0, 2, 4, 9))
            assertEquals(null, CursorExecutionGuard.deletionStart(combined, position, 1))
        for (n in listOf(0, -2, 3, 51)) assertEquals(null, CursorExecutionGuard.deletionStart(text, 2, n))
    }

    @Test fun movesTheRequestedNumberOfCharactersInAndOutOfDictation() {
        for (count in 1..50) {
            assertEdit("向上移动${count}个光标", CommandRouting.Decision.MoveCursor(-count))
            assertEdit("向下移动${count}个光标", CommandRouting.Decision.MoveCursor(count))
        }
        assertEdit("向上移动五十个光标", CommandRouting.Decision.MoveCursor(-50))
        assertEdit("向下移动一个光标", CommandRouting.Decision.MoveCursor(1))
        assertEdit("光标向左移动三个字。", CommandRouting.Decision.MoveCursor(-3))
        assertEdit("光标往后移４０步", CommandRouting.Decision.MoveCursor(40))
    }

    @Test fun ignoresOutOfRangeCountsBeforeOrdinaryRoutesOrDictationInsertion() {
        for (count in listOf("51", "五十一", "５１", "99", "一百", "171", "9999999999999999999", "零", "-1", "1.5", "十十")) {
            assertEdit("向上移动${count}个光标", CommandRouting.Decision.IgnoreCursorMove)
            assertEdit("向下移动${count}个光标", CommandRouting.Decision.IgnoreCursorMove)
        }
    }

    @Test fun preservesExistingOneStepCommandsAndOrdinaryDictation() {
        assertEquals("text_cursor_left", (command("光标左移") as CommandRouting.Decision.DispatchCommand).action)
        assertEquals("swipe_down", (command("向下滑动") as CommandRouting.Decision.DispatchCommand).action)
        assertEquals(
            CommandRouting.DictationContentDecision.EditInDictation("光标右移"),
            CommandRouting.planDictationContent("光标右移"),
        )
        for (text in listOf("他说要向上移动三个光标", "我明天去看看薅羊毛的教程", "点击三")) {
            assertEquals(
                CommandRouting.DictationContentDecision.InsertText(text),
                CommandRouting.planDictationContent(text),
            )
        }
    }

    @Test fun appliesOrdinaryReplacementAndCharacterExamplesInAndOutOfDictation() {
        assertEdit("把不错改成很好", CommandRouting.Decision.Replace("不错", "很好"))
        assertEdit("把你好的好改成薅羊毛的薅。", CommandRouting.Decision.Replace("你好的好", "薅羊毛的薅"))
        assertEquals("你薅啊，美好的一天", edited("你好啊，美好的一天", "你好的好", "薅羊毛的薅"))
        assertEquals("你薅啊", edited("你好啊", "你好的好", "薅羊毛的好"))
        assertEquals("们好啊", edited("你好啊", "你好的你", "你们的吻"))
        assertEquals("你喝啊", edited("你好啊", "你好的好", "喝水的喝"))
        assertEquals("很好", edited("不错", "不措", "很好"))
        assertEquals("学校的书", edited("朋友的书", "朋友的书", "学校的书"))
        assertEquals("不合适的事", edited("这件事", "这件事", "不合适的事"))
        assertEquals("目光", edited("目的", "目的的的", "光明的光"))
    }

    @Test fun eitherSideCanUseAnExampleEvenIfTheSpokenCharacterWasTranscribedWrong() {
        assertEdit("把严肃的严改成发炎的炎", CommandRouting.Decision.Replace("严肃的严", "发炎的炎"))
        for (from in listOf("严", "严肃的严", "严肃的盐"))
            for (to in listOf("发炎的炎", "炎症的严", "发炎的盐"))
                assertEquals("炎症", edited("严症", from, to))
        assertEquals("我有炎症", edited("我有严症", "炎症", "炎症"))
        assertEquals("我有炎症", edited("我有严症", "炎症的严", "发炎的炎"))
        assertEquals("字是晴", edited("字是情", "心情的晴", "晴天的情"))
        assertEquals("你好，您好", edited("你好，你好", "你好", "您好"))
        assertEquals("你好，您好", edited("你好，你好", "你好", "您好", cursor = 3))
        assertEquals(TextReplacement.Result.Ambiguous, TextReplacement.resolve("你好， 你好", "你好", "您好", 3))
        assertEquals(TextReplacement.Result.Ambiguous,
            TextReplacement.resolve("严格，严症", "严肃的严", "炎症的炎", 5))
        assertEquals(TextReplacement.Result.Missing, TextReplacement.resolve("一天", "烟", "火", 2))
        assertEquals(TextReplacement.Result.UnclearCharacter, TextReplacement.resolve("严症", "严", "严", 2))
    }

    @Test fun editsTheOccurrenceClosestToTheCursorAndLeavesAmbiguousTextAlone() {
        assertEquals("你好，你薅", edited("你好，你好", "你好的好", "薅羊毛的薅", cursor = 5))
        assertEquals("你薅，你好", edited("你好，你好", "你好的好", "薅羊毛的薅", cursor = 0))
        assertEquals(
            TextReplacement.Result.Ambiguous,
            TextReplacement.resolve("你好，你好", "你好的好", "薅羊毛的薅", cursor = 3),
        )
        assertEquals(
            TextReplacement.Result.Missing,
            TextReplacement.resolve("美好的一天", "你好的好", "薅羊毛的薅", cursor = 0),
        )
        assertEquals(
            TextReplacement.Result.UnclearCharacter,
            TextReplacement.resolve("你好", "你好的好", "喝水的笔", cursor = 2),
        )
    }

    @Test fun bothTranscribedSidesCanBeDisambiguatedButLiteralSpellingWins() {
        for ((from,to) in listOf("严肃的严" to "发言的严", "盐" to "发炎的炎", "炎" to "炎症的炎",
                "严肃的盐" to "消炎药的盐", "盐" to "消炎的盐", "严" to "严症的严"))
            assertEquals("我有炎症", edited("我有严症", from, to))
        assertEquals("言症", edited("严症", "严", "发言的言"))
        assertEquals(TextReplacement.Result.Missing, TextReplacement.resolve("严症", "盐", "烟", 2))
        assertEquals(TextReplacement.Result.Ambiguous, TextReplacement.resolve("严言", "盐", "发炎的炎", 2))
    }

    private val terms by lazy { File("src/main/assets/dictation_terms.tsv").useLines(block = DictationTerms::fromLines) }

    private fun edited(text: String, find: String, replacement: String, cursor: Int = text.length): String {
        val result = TextReplacement.resolve(text, find, replacement, cursor) { terms.correct(it) } as TextReplacement.Result.Change
        return text.replaceRange(result.range, result.replacement)
    }
}

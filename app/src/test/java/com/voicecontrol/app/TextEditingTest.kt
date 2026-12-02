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

    private fun edited(text: String, find: String, replacement: String, cursor: Int = text.length): String {
        val result = TextReplacement.resolve(text, find, replacement, cursor) as TextReplacement.Result.Change
        return text.replaceRange(result.range, result.replacement)
    }
}

package com.voicecontrol.app

import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LabModelStreamTest {
    private val done = "data: [DONE]\n\n"
    private val stop = """data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{}}""" + "\n\n"
    private val usage = """data: {"choices":[],"usage":{"total_tokens":51}}""" + "\n\n"

    private fun piece(text: String, finish: String? = null): String {
        val delta = JSONObject().put("content", text)
        val choice = JSONObject().put("delta", delta).put("finish_reason", finish ?: JSONObject.NULL)
        return "data: " + JSONObject().put("choices", JSONArray().put(choice)) + "\n\n"
    }

    private fun read(sse: String, preview: (String) -> Unit = {}): String? =
        LabModelStream.read(Buffer().writeUtf8(sse), { true }, preview)

    @Test fun joinsOnlyContentAndPreviewsEachNewPrefixInOrder() {
        val intro = "\uFEFF: keep-alive\n\n" +
            """data:{"choices":[{"delta":{"role":"assistant","content":""}}]}""" + "\n\n" +
            """data: {"choices":[{"delta":{"content":null,"reasoning_content":"隐藏的思考"}}]}""" + "\n\n"
        val first = "{\"answer\":\""
        val last = """拼图游戏"}"""
        val stream = intro + piece(first) + piece("这是") + piece(last) + stop + usage + done
        val previews = mutableListOf<String>()
        val expected = first + "这是" + last
        assertEquals(expected, read(stream.replace("\n", "\r\n")) { previews += it })
        assertEquals(listOf(first, first + "这是", expected), previews)
    }

    @Test fun acceptsAStopWithFinalContentAndDoesNotParseStringsAsControlEvents() {
        val text = "第一行\n第二行 [DONE] " + "[".repeat(80) + " \" } "
        assertEquals(text, read(piece(text, "stop") + done))
        assertEquals("好", read(piece("好") + stop + """data: {"usage":{}}""" + "\n\n" + done))
        assertEquals("好", read(piece("好") + """data: {"choices":[{"finish_reason":"stop"}]}""" + "\n\n" + done))
    }

    @Test fun partialOrAbnormalCompletionsNeverReturnAnAnswer() {
        val a = piece("预览")
        for (stream in listOf("", done, stop + done, a, a + stop, a + done, a + stop + "data: [DON",
            a + stop + stop + done, a + stop + piece("迟到") + done, a + usage + done,
            piece("  ") + stop + done, piece("过长", "length") + done,
            piece("无效", "content_filter") + done, piece("失败", "error") + done)) {
            assertNull(stream, read(stream))
        }
        val previews = mutableListOf<String>()
        assertNull(read(a + stop) { previews += it })
        assertEquals(listOf("预览"), previews)
    }

    @Test fun malformedFramesAndNonTextActionsFailClosed() {
        for (line in listOf(
            """{"choices":[{"delta":{"content":"单次响应"}}]}""",
            "event: error", "data: ", "data: {", "data: {}{}", "data: []",
            """data: {"error":{"message":"错误"},"choices":[],"usage":{}}""",
            """data: {"choices":[]}""", """data: {"choices":[{}]}""",
            """data: {"choices":[{"delta":{"content":42}}]}""",
            """data: {"choices":[{"index":1,"delta":{}}]}""",
            """data: {"choices":[{"delta":{}},{"delta":{}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[]}}]}""",
            """data: {"choices":[{"delta":{"function_call":{}}}]}""",
            "data: {\"x\":" + "[".repeat(50) + "]".repeat(50) + "}"
        )) {
            assertNull(line, read(piece("已有内容") + line + "\n\n" + stop + done))
        }
        val broken = Buffer().writeUtf8(piece("已有内容") + ": ").writeByte(0xc0).writeUtf8("\n" + stop + done)
        assertNull(LabModelStream.read(broken, { true }, {}))
    }

    @Test fun respectsByteLineAndAccumulatedContentLimits() {
        val tail = piece("回答") + stop + done
        assertNull(read(":" + "字".repeat(6000) + "\n" + tail))
        assertNull(read(":" + "x".repeat(16_385)))
        assertNull(read("\n".repeat(1024) + tail))
        assertNull(read((":" + "x".repeat(8000) + "\n").repeat(34) + tail))
        val max = "一".repeat(4096)
        assertEquals(max, read(piece(max) + stop + done))
        val previews = mutableListOf<String>()
        assertNull(read(piece(max) + tail) { previews += it })
        assertEquals(listOf(max), previews)
    }

    @Test fun cancellationStopsBeforeReadingOrExposingMoreOutput() {
        val input = Buffer().writeUtf8(piece("第一") + piece("句") + stop + done)
        val size = input.size
        assertNull(LabModelStream.read(input, { false }) { fail("不能预览") })
        assertEquals(size, input.size)
        var live = true
        val previews = mutableListOf<String>()
        assertNull(LabModelStream.read(input, { live }) {
            previews += it
            live = false
        })
        assertEquals(listOf("第一"), previews)
        assertTrue(input.size > 0)
    }
}

package com.voicecontrol.app

import java.io.File
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LabToolsTest {
    @Test fun productionActionsMatchTheToolCatalogue() {
        val file = listOf(File("src/main/assets/commands.json"),File("app/src/main/assets/commands.json")).first { it.isFile }
        val actions = Regex("\"action\"\\s*:\\s*\"([^\"]+)\"").findAll(file.readText()).map { it.groupValues[1] }.toSet()
        assertEquals(actions,LabTools.commands.keys)
        val schema = LabTools.functions().getJSONObject(0).getJSONObject("function").getJSONObject("parameters")
        val options = schema.getJSONObject("properties").getJSONObject("action").getJSONArray("enum")
        assertEquals(LabTools.all,(0 until options.length()).map { options.getString(it) }.toSet())
        for (id in actions) assertTrue(id, LabTools.valid(LabTools.Call(id)))
    }

    private fun chunk(name: String, text: String, index: Int = 0) = "data: " +
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":$index,"function":{$name"arguments":""" +
        JSONObject.quote(text) + "}}]}}]}\n\n"
    private val first = chunk(""""name":"phone",""","""{"action":"screen_""")
    private val last = chunk("","""record","arg":""}""")
    private val stop = "data: " + """{"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":105,"completion_tokens":8,"prompt_cache_hit_tokens":64}}""" + "\n\ndata: [DONE]\n\n"
    @Test fun onlyOneCompleteToolMayExecuteAndOnlyFromChat() {
        fun read(body: String, allow: Boolean = true) = LabModelStream.readResponse(
            Buffer().writeUtf8(body),{true},allow,{},{fail("partial tool")})
        assertEquals(LabTools.Call("screen_record"),LabTools.parse(read(first+last+stop)!!))
        for (bad in listOf(first,first+last,first+stop,first+last+stop.substringBefore("[DONE]"),
            first+first+last+stop,first+chunk("","""record"}""",1)+stop,first+last+stop.replace("tool_calls","stop"),
            first.replace("phone","other")+last+stop, first+last+stop.replace("{}", """{"content":"yes"}""")))
            assertNull(bad,read(bad))
        assertNull(read(first+last+stop,false))
        for (bad in listOf("""{"action":"record"}""","""{"action":"tap","action":"exit_session"}""",
            """{"action":"repeat","arg":"11"}""","""{"action":"slider_up","arg":"0"}""",
            """{"action":"tap","arg":"also"}""","""{"action":"insert","arg":"密码123456"}"""))
            assertNull(bad, LabTools.parse(bad))
    }

    @Test fun deepseekToolTransportUsesTheSameCachePrefixAndReportsUsageJustOnce() {
        val requests = mutableListOf<JSONObject>()
        val tokens = mutableListOf<LabUsage?>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req=chain.request()
            requests.add(JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8()))
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body((first+last+stop).toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val client=LabModel(http,meter = { tokens.add(it) })
        for (text in listOf("帮我录一下屏","把接下来的操作录下来")) {
            val result=client.converse("mock",text,emptyList(),null,LabTools.Context()) {true}
            val call = (result.plan as LabDialogue.Reply.Action).call
            assertEquals("screen_record",call.action)
            assertEquals(LabTools.Gate.RUN,LabTools.gate(text,call))
        }
        assertEquals(List(2){LabUsage(105,8,64)},tokens)
        assertEquals(2,requests.size)
        for (req in requests) {
            assertFalse(req.has("response_format"))
            assertEquals("phone",req.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getString("name"))
            assertEquals(requests.first().getJSONArray("messages").getJSONObject(0).toString(),req.getJSONArray("messages").getJSONObject(0).toString())
        }
    }

    @Test fun explicitMenuLookupDoesNotNeedConfirmationJustBecauseTheMenuHasAnotherName() {
        val user = "帮我找到调字号的地方"
        val nav = LabTools.Call("navigate","字体样式和大小")
        assertEquals(LabTools.Gate.RUN,LabTools.gate(user,nav))
        assertEquals(LabTools.Gate.RUN,LabTools.gate("找字体",LabTools.Call("navigate","字体大小")))
        for (other in listOf("在微信里找字号","帮我找字号或者收藏","我说找字号","不要找字号",
            "你知道怎么找字号吗","找字体商城","帮我找字号的截图","帮我找支付密码"))
            assertNotEquals(other,LabTools.Gate.RUN,LabTools.gate(other,nav))
        for (other in listOf(LabTools.Call("navigate","锁屏"),LabTools.Call("navigate","未知应用字体大小"),
            LabTools.Call("tap_text","字体样式和大小"),LabTools.Call("lock_screen"),LabTools.Call("text_clear")))
            assertNotEquals(other.title,LabTools.Gate.RUN,LabTools.gate(user,other))
    }

    @Test fun commandsCannotLeakFromAnswersOrFromOldOrContradictoryModelRequests() {
        for (reply in listOf("给我讲个故事","我刚才在看电视","为什么需要录屏","帮我想一句话","不要打开录屏"))
            assertFalse(reply,LabTools.offer(reply))
        for ((user,call) in listOf("请向右滑" to LabTools.Call("swipe_left"),
            "帮我把声音调低" to LabTools.Call("volume_up"),
            "请把六号滑块调低" to LabTools.Call("slider_down","7"),
            "把六号滑块往上加一点" to LabTools.Call("tap_number","1"),
            "我想打开录音" to LabTools.Call("screen_record"))) {
            assertNotEquals(user,LabTools.Gate.RUN,LabTools.gate(user,call))
        }
    }

    @Test fun structuredCompatibilityAndUsageInNonStreamingResponses() {
        for (vendor in listOf(LabProfile.Provider.GLM,LabProfile.Provider.KIMI,LabProfile.Provider.CUSTOM)) {
            val profile=LabProfile.make(vendor,"example","https://example.org/v1")!!
            var count = 0
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val req=chain.request()
                val payload = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
                assertFalse(payload.has("tools"))
                assertTrue(payload.toString().contains("volume_down"))
                val data = """{"usage":{"prompt_tokens":100,"completion_tokens":9},"choices":[{"finish_reason":"stop","message":{"content":"{\"action\":\"volume_down\",\"arg\":\"\"}"}}]}"""
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                    .body(data.toResponseBody("application/json".toMediaType())).build()
            }.build()
            val client = LabModel(http,profile,meter = { assertEquals(LabUsage(100,9,null),it); count++ })
            val result=client.converse("mock","现在太响了给我轻一些",emptyList(),null,LabTools.Context()) {true}
            assertEquals(LabDialogue.Reply.Action(LabTools.Call("volume_down")),result.plan)
            assertEquals(1,count)
        }
    }

    @Test fun checkDifferentIntentFamiliesNotOnlyScreenRecord() {
        for ((text,id) in listOf("声音小一点" to "volume_down","给我划到下一页" to "swipe_up",
            "帮我看看后台" to "open_recents","把屏幕上的编号显示出来" to "show_labels",
            "放大一点" to "zoom_in","来张截图" to "take_screenshot","帮我退回上一页" to "go_back"))
            assertEquals(text,LabTools.Gate.RUN,LabTools.gate(text,LabTools.Call(id)))
        for (text in listOf("不要录屏","我刚才在录屏","怎么打开录屏","如果我想把屏幕录下来","帮我付款","你好"))
            assertEquals(text,LabTools.Gate.REJECT,LabTools.gate(text,LabTools.Call("screen_record")))
        assertEquals(LabTools.Gate.CONFIRM,LabTools.gate("帮我调低音量",LabTools.Call("lock_screen")))
        assertEquals(LabUsage(11,1,8),LabUsage.from(JSONObject("""{"prompt_tokens":11,"completion_tokens":1,"prompt_tokens_details":{"cached_tokens":8}}""")))
        assertNull(LabUsage.from(JSONObject("""{"prompt_tokens":"abc"}""")))
    }
}

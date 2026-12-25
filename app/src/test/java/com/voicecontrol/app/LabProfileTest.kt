package com.voicecontrol.app

import javax.crypto.KeyGenerator
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LabProfileTest {
    private val custom = LabProfile.make(LabProfile.Provider.CUSTOM,"vision-1","https://example.org/v1/")!!
    private val profiles = LabProfile.Provider.values().map {
        if (it == LabProfile.Provider.CUSTOM) custom else LabProfile.make(it,it.defaultModel)!!
    }

    @Test fun keysStayWithTheirServiceAndOldDefaultsStillWork() {
        assertEquals(LabProfile.default,LabProfile.parse(null))
        assertEquals("ai",LabProfile.default.binding("ai"))
        assertEquals("https://example.org/v1/chat/completions",custom.url)
        assertEquals(custom,LabProfile.make(custom.provider,custom.model,custom.url))
        val secret = KeyGenerator.getInstance("AES").generateKey()
        for (p in profiles) {
            assertEquals(p,LabProfile.parse(p.identity))
            val saved = LabKey.seal(secret,p.binding("ai"),"test-only")
            for (other in profiles) {
                assertEquals(if (other == p) "test-only" else null,LabKey.open(secret,other.binding("ai"),saved))
            }
        }
        for (bad in listOf("http://example.org", "https://x@y", "https://x?key=1", "https://x/#fragment","")) {
            assertNull(LabProfile.make(custom.provider,"model",bad))
        }
        assertNull(LabProfile.parse("GLM|model|https://example.org"))
    }

    @Test fun selectedServiceHandlesBothChatAndPictureWithoutNetwork() {
        for (p in profiles) for (photo in listOf(null, "YWJj")) {
            var calls = 0
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                calls++
                val request = chain.request()
                assertEquals(p.url,request.url.toString())
                val raw = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                val body = JSONObject(raw)
                assertEquals(p.model,body.getString("model"))
                assertTrue(body.getBoolean("stream"))
                assertFalse(raw.contains("test-only"))
                assertEquals(2,body.getJSONArray("messages").length())
                assertEquals(photo != null,raw.contains("data:image/jpeg;base64,"))
                if (p == custom) assertFalse(body.has("thinking"))
                val answer = JSONObject.quote("""{"say":"一只猫"}""")
                val payload = "data: {\"choices\":[{\"delta\":{\"content\":" + answer +
                    "}}]}\n\ndata: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("mock")
                    .body(payload.toResponseBody("text/event-stream".toMediaType())).build()
            }.build()
            val reply = LabModel(client,p).converse("test-only",if (photo == null) "你好" else "这是什么",emptyList(),photo) { true }
            assertEquals(p.display,LabDialogue.Reply.Say("一只猫"),reply.plan)
            assertEquals(1,calls)
        }
    }

    @Test fun casualScreenQuestionsGoDirectlyToVisionButNormalSpeechDoesNot() {
        val c = LabConversation()
        listOf("哎，这个是什么东西？","这是啥","这是什么品种","那个是什么牌子").forEach {
            assertEquals(it,LabConversation.Mode.READ,c.mode(it))
        }
        listOf("这是什么原理","我想问你一个问题","别看屏幕","刚才我们说的那个是什么","这是什么时候").forEach {
            assertNotEquals(it,LabConversation.Mode.READ,c.mode(it))
        }
    }

    @Test fun onlyTheUsersDirectCommandsCanUseLocalControls() {
        fun direct(value: String) = LabConversation.direct(value) { it == "向上滑动" }
        assertEquals("向上滑动",direct("小助手请帮我向上滑动"))
        assertEquals("点击评论",direct("帮我点击评论"))
        assertEquals("点击6",direct("小助手点击6"))
        for (word in listOf("怎么向上滑动","刚才我说点击评论","不要点击评论","小助手点击6？",
            "帮我点击绿色的洗发水","小助手帮我粘贴密码","帮我输入密码123456")) assertNull(word,direct(word))
        assertEquals(LabConversation.Password.PASTE,LabConversation.password("小助手，帮我粘贴密码"))
        assertEquals(LabConversation.Password.KEYBOARD,LabConversation.password("帮我输入密码"))
        for (word in listOf("请别粘贴密码","帮我粘贴密码？","我想问怎么输入密码","点击密码","输入密码123")) {
            assertNull(word,LabConversation.password(word))
        }
    }

    @Test fun onlyAMatchingSideBadgeCanBeIgnoredAndOnlyForReading() {
        fun badge(read: Boolean=true, matches: Boolean=true, active: Boolean=false, x: Int=850, height: Int=260) =
            LabViewFrame.sideBadge(read,matches,active,1000,2000,x,x+150,height)
        assertTrue(badge())
        assertFalse(badge(read=false))
        assertFalse(badge(matches=false))
        assertFalse(badge(active=true))
        assertFalse(badge(x=420))
        assertFalse(badge(height=1200))
        val area = LabViewFrame.Area("example",1,0,0L,0,0,1000,2000,0,0,1000,2000,readOnly=true)
        val frame = LabViewFrame(area,"YWJj",IntArray(area.rows*area.cols))
        assertNull(frame.point(500,500))
    }
}

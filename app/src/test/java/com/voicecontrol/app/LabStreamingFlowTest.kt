package com.voicecontrol.app

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LabStreamingFlowTest {
    private val page = LabNavigator.Screen("page","com.example",listOf(
        LabNavigator.Target(2,"首页"),LabNavigator.Target(20,"我的")))
    private fun event(text: String) =
        "data: {\"choices\":[{\"delta\":{\"content\":" + JSONObject.quote(text) + "}}]}\n\n"
    private val finish = "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"

    @Test fun interimStatusUsesOnlyUniqueLocalLabels() {
        assertNull(LabModel.menuStatus("""{"id":2""",page))
        assertNull(LabModel.menuStatus("""{"id":99,"text":"伪造信息"}""",page))
        assertNull(LabModel.menuStatus("""{"id":2,""",page.copy(unavailable=listOf("首页"))))
        assertEquals("正在核对「我的」",LabModel.menuStatus("""{"id":20,"next":""",page))
        val task = requireNotNull(LabVisual.task("指出蓝色方块"))
        assertEquals("正在找位置",LabModel.visualStatus("""{"action":"tap",""",task))
        assertNull(LabModel.visualStatus("""{"action":"drag",""",task))
        assertNull(LabModel.visualStatus("""{"action":"点这里",""",task))
    }

    @Test fun realClientEmitsOneStatusAndRequiresFinishedRequest() {
        val first = event("""{"id":2""") + event("""0,"destination":"历史记录",""")
        val complete = first + event(""""next":[]}""")
        val states = mutableListOf<String>()
        var wire = complete + finish
        var live = true
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val payload = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            assertTrue(JSONObject(payload).getBoolean("stream"))
            assertFalse(payload.contains("image_url"))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("mock")
                .body(wire.toResponseBody("text/event-stream; charset=utf-8".toMediaType())).build()
        }.build()
        val model = LabModel(http) { states.add(it) }
        fun read() = model.ask("fake","打开历史记录",page,emptyList()) { live }.plan
        assertEquals(20,read()?.id)
        assertEquals(listOf("正在核对「我的」"),states)
        wire = complete
        assertNull(read())
        wire = complete + finish
        val interrupt = LabModel(http) { live = false }
        assertNull(interrupt.ask("fake","打开历史记录",page,emptyList()) { live }.plan)
        live = true
        wire = event("""{"ask":[20,2]}""") + finish
        val choice = requireNotNull(read())
        assertEquals(listOf(20,2),choice.ask)
        assertNull(page.uniqueTarget(choice.id))
    }

    @Test fun aCorrectionRequiresItsOwnGoalOrANewVisualPrefix() {
        assertEquals("打开微信朋友圈",LabPolicy.followUp("不对，改成打开微信朋友圈")?.goal)
        assertEquals("微信收藏",LabPolicy.followUp("改去微信收藏")?.goal)
        assertEquals("看屏幕点这个？",LabPolicy.followUp("改成看屏幕点这个？")?.goal)
        for (word in listOf("改成","改成蓝色的","不对，换成左边那个","改成帮我发送消息","改成付款")) {
            assertNull(word,LabPolicy.followUp(word))
        }
    }
}

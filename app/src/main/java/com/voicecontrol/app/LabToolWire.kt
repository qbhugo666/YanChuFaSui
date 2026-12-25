package com.voicecontrol.app

import org.json.JSONObject

/** 原生工具调用的参数可以被拆在几十个 SSE 帧中，只消费完整的单次调用。 */
internal class LabToolWire {
    private val args = StringBuilder()
    private var id: String? = null
    private var named = false
    val started get() = named

    fun append(delta: JSONObject?): Boolean {
        if (delta == null) return named
        if (!delta.isNull("function_call") || !delta.isNull("content") && delta.optString("content").isNotBlank()) return false
        if (delta.isNull("tool_calls")) return named
        val calls = delta.optJSONArray("tool_calls") ?: return false
        if (calls.length() != 1) return false
        val call = calls.optJSONObject(0) ?: return false
        if (call.has("index") && call.opt("index") != 0) return false
        if (!call.isNull("type") && call.opt("type") != "function") return false
        if (!call.isNull("id")) {
            val value = call.opt("id") as? String ?: return false
            if (value.isBlank() || id != null && id != value) return false
            id = value
        }
        val fn = call.optJSONObject("function") ?: return false
        if (!fn.isNull("name") && fn.opt("name") != "") {
            if (named || fn.opt("name") != "phone") return false
            named = true
        }
        if (!named) return false
        if (!fn.isNull("arguments")) {
            val part = fn.opt("arguments") as? String ?: return false
            if (args.length + part.length > 512) return false
            args.append(part)
        }
        return true
    }

    fun finish(): String? = args.toString().takeIf { named && LabTools.parse(it) != null }
}

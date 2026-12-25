package com.voicecontrol.app

import okio.BufferedSource
import org.json.JSONObject
import org.json.JSONTokener

/** DeepSeek 的单选、逐行 data 流。预览只是尚未验证的片段，不能作为动作或最终结果。 */
internal object LabModelStream {
    private const val MAX_BYTES = 256 * 1024L
    private const val MAX_LINE = 16 * 1024L
    private const val MAX_LINES = 1024
    private const val MAX_CONTENT = 4096

    fun read(source: BufferedSource, active: () -> Boolean, preview: (String) -> Unit): String? =
        readResponse(source,active,false,{},preview)

    fun readResponse(source: BufferedSource, active: () -> Boolean, tools: Boolean,
                     usage: (LabUsage?) -> Unit, preview: (String) -> Unit): String? {
        val content = StringBuilder()
        val function = if (tools) LabToolWire() else null
        var tokens: LabUsage? = null
        var remaining = MAX_BYTES
        var stopped = false
        try {
            for (n in 0 until MAX_LINES) {
                if (!active() || remaining <= 0L) return null
                // 先限制查找范围，再分配字符串。即使没有换行，也不能无限读取。
                val size = source.indexOf('\n'.code.toByte(), 0L, minOf(remaining, MAX_LINE + 1))
                if (size < 0L) return null
                val raw = source.readByteArray(size).decodeToString(throwOnInvalidSequence = true)
                source.skip(1L)
                remaining -= size + 1
                val line = (if (n == 0) raw.removePrefix("\uFEFF") else raw).removeSuffix("\r")
                if (line.isBlank() || line.startsWith(':')) continue
                if (!line.startsWith("data:")) return null
                val data = line.substring(5).trim()
                if (data == "[DONE]") {
                    if (!stopped || !active()) return null
                    usage(tokens)
                    return content.toString().takeIf { it.isNotBlank() }
                }

                val chunk = chunk(data) ?: return null
                if (!chunk.isNull("error")) return null
                LabUsage.from(chunk.optJSONObject("usage"))?.let { tokens = it }
                val choices = chunk.optJSONArray("choices")
                // 兼容把 usage 放在 stop 帧内或另发空 choices 的服务。
                if (chunk.optJSONObject("usage") != null && (!chunk.has("choices") || choices?.length() == 0)) continue
                if (stopped || choices == null || choices.length() != 1) return null
                val choice = choices.getJSONObject(0)
                if (choice.has("index") && choice.opt("index") != 0) return null
                val reason = choice.opt("finish_reason").takeUnless { choice.isNull("finish_reason") }
                if (reason != null && reason != "stop" && reason != "tool_calls") return null
                stopped = reason != null
                if (function != null && (function.started || reason == "tool_calls" ||
                        choice.optJSONObject("delta")?.isNull("tool_calls") == false)) {
                    if (content.isNotBlank() || !function.append(choice.optJSONObject("delta")) ||
                        stopped && reason != "tool_calls") return null
                    if (stopped) content.append(function.finish() ?: return null)
                    continue
                }
                if (reason == "tool_calls") return null
                if (stopped && choice.isNull("delta")) continue
                val delta = choice.getJSONObject("delta")
                if (!delta.isNull("tool_calls") || !delta.isNull("function_call")) return null
                if (delta.isNull("content")) continue
                val piece = delta.opt("content") as? String ?: return null
                if (piece.isEmpty()) continue
                if (content.length + piece.length > MAX_CONTENT || !active()) return null
                content.append(piece)
                preview(content.toString())
            }
        } catch (_: Exception) {
            // 网络断开、取消、无效编码或损坏的分片都不交付半句。
        }
        return null
    }

    private fun chunk(data: String): JSONObject? {
        if (!data.startsWith('{') || !data.endsWith('}')) return null
        // 限制递归解析的深度。正文里的括号属于 JSON 字符串，不计入嵌套。
        var depth = 0
        var quoted = false
        var escaped = false
        for (c in data) {
            when {
                escaped -> escaped = false
                quoted && c == '\\' -> escaped = true
                c == '"' -> quoted = !quoted
                quoted -> if (c.code < 32) return null
                c == '{' || c == '[' -> if (++depth > 24) return null
                c == '}' || c == ']' -> if (--depth < 0) return null
                c == '/' || c == '\'' || c == '#' -> return null
            }
        }
        if (quoted || depth != 0) return null
        val reader = JSONTokener(data)
        val obj = reader.nextValue() as? JSONObject ?: return null
        return obj.takeIf { reader.nextClean() == '\u0000' }
    }
}

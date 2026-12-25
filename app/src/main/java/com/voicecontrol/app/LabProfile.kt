package com.voicecontrol.app

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** 服务地址、模型与密钥必须同时切换，旧配置没有提供商字段时只认原来的 DeepSeek。 */
internal data class LabProfile private constructor(val provider: Provider, val model: String, val url: String) {
    enum class Provider(val label: String, val defaultModel: String, val endpoint: String) {
        DEEPSEEK("DeepSeek","deepseek-flash","https://api.deepseek.com/chat/completions"),
        GLM("智谱","glm-4.6v","https://open.bigmodel.cn/api/paas/v4/chat/completions"),
        KIMI("Kimi","kimi-k2.6","https://api.moonshot.cn/v1/chat/completions"),
        CUSTOM("自定义","", "")
    }

    val display get() = if (provider == Provider.CUSTOM) url.toHttpUrlOrNull()!!.host else provider.label
    val identity get() = listOf(provider.name,model,url).joinToString("|")
    fun binding(alias: String) = if (this == default) alias else "$alias|$identity"

    fun options(payload: JSONObject): JSONObject {
        payload.put("model",model).put("max_tokens",192).put("stream",true)
        when (provider) {
            Provider.DEEPSEEK -> payload.put("thinking", JSONObject().put("type","disabled"))
                .put("response_format",JSONObject().put("type","json_object"))
            Provider.KIMI -> if (model.startsWith("kimi-k3")) {
                payload.put("reasoning_effort","low").put("max_tokens",1536)
            } else if (model.startsWith("kimi-k2.6") || model.startsWith("kimi-k2.5"))
                payload.put("thinking",JSONObject().put("type","disabled"))
            Provider.GLM -> if (model.startsWith("glm-4.6v",ignoreCase=true))
                payload.put("thinking",JSONObject().put("type","disabled"))
            else -> Unit
        }
        return payload
    }

    companion object {
        val default = LabProfile(Provider.DEEPSEEK,Provider.DEEPSEEK.defaultModel,Provider.DEEPSEEK.endpoint)
        private val name = Regex("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,119}")
        fun make(provider: Provider, model: String, address: String = ""): LabProfile? {
            val value = model.trim()
            if (!name.matches(value)) return null
            if (provider != Provider.CUSTOM) return LabProfile(provider,value,provider.endpoint)
            val base = address.trim().trimEnd('/')
            if (base.length !in 9..384 || base.any { it.isWhitespace() || it in "|?#@\\" }) return null
            val endpoint = base.toHttpUrlOrNull() ?: return null
            if (!endpoint.isHttps || endpoint.username.isNotEmpty() || endpoint.password.isNotEmpty()) return null
            val full = if (endpoint.encodedPath.endsWith("/chat/completions")) endpoint
                else endpoint.newBuilder().addPathSegments("chat/completions").build()
            return LabProfile(provider,value,full.toString())
        }

        fun parse(value: String?): LabProfile? {
            if (value == null) return default
            val parts = value.split('|')
            if (parts.size != 3) return null
            val provider = Provider.values().firstOrNull { it.name == parts.first() } ?: return null
            return make(provider,parts[1],parts[2])?.takeIf { it.identity == value }
        }
    }
}

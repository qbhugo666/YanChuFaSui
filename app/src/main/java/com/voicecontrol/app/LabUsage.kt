package com.voicecontrol.app

import android.content.Context
import org.json.JSONObject

/** 仅统计服务返回的数字。没有 usage 的应答另计，不能把没拿到的用量当成免费。 */
internal data class LabUsage(val input: Long, val output: Long, val cached: Long?) {
    companion object {
        fun from(json: JSONObject?): LabUsage? {
            fun value(obj: JSONObject?, name: String): Long? {
                val raw = obj?.opt(name)
                return if (raw is Long || raw is Int) (raw as Number).toLong().takeIf { it in 0..100_000_000 } else null
            }
            val input = value(json,"prompt_tokens") ?: return null
            val output = value(json,"completion_tokens") ?: return null
            val cached = value(json,"prompt_cache_hit_tokens") ?:
                value(json?.optJSONObject("prompt_tokens_details"),"cached_tokens")
            return LabUsage(input, output, cached?.takeIf { it <= input })
        }

        private fun store(context: Context) = context.getSharedPreferences("assistant_usage",Context.MODE_PRIVATE)
        @Synchronized fun add(context: Context, usage: LabUsage?) {
            val prefs = store(context)
            val edit = prefs.edit()
            fun add(key: String, by: Long) { edit.putLong(key,prefs.getLong(key,0L) + by) }
            add("responses",1)
            if (usage != null) {
                add("reported",1)
                add("input",usage.input)
                add("output",usage.output)
                usage.cached?.let { add("hits",it); add("coverage",usage.input) }
            }
            edit.apply()
        }
        fun reset(context: Context) = store(context).edit().clear().apply()
        fun summary(context: Context): String {
            val prefs = store(context)
            fun count(key: String) = prefs.getLong(key,0L)
            val total = count("responses")
            if (total == 0L) return "还没有模型用量记录"
            val reported = count("reported")
            if (reported == 0L) return "共 $total 次响应，服务未返回用量"
            val cache = if (count("coverage") > 0) "缓存命中 "+count("hits")+" / "+count("coverage")
                else "服务未返回缓存数据"
            return "输入 "+count("input")+"　输出 "+count("output")+"\n"+cache+"\n共 $total 次响应，$reported 次返回用量"
        }
    }
}

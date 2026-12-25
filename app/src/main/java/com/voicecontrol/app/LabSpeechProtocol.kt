package com.voicecontrol.app

import okhttp3.Request
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** 豆包流式语音识别 2.0。协议字段大端，PCM16 小端，压缩仅在发送线程进行。 */
internal object LabSpeechProtocol {
    // https://docs.volcengine.com/docs/doubao-voice/bidirectional-streaming-automatic-speech-recognition-websocket
    private const val URL = "wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async"
    private const val RESOURCE = "volc.seedasr.sauc.duration"
    const val MAX_RESPONSE = 65536
    private const val CONFIG = """{
        "user":{"uid":"voicecontrol"},
        "audio":{"format":"pcm","codec":"raw","rate":16000,"bits":16,"channel":1},
        "request":{"model_name":"bigmodel","result_type":"full","enable_itn":true,
                   "enable_punc":false,"enable_ddc":false,"enable_nonstream":false}
    }"""

    fun request(key: String): Request {
        require(key.length in 8..512 && key.all { it.code in 33..126 })
        return Request.Builder().url(URL)
            .header("X-Api-Key", key)
            .header("X-Api-Resource-Id", RESOURCE)
            .header("X-Api-Request-Id", UUID.randomUUID().toString())
            .build()
    }

    // 首包只含固定的音频格式和模型参数，可复用不可变字节；鉴权、请求 ID 和音频始终逐句生成。
    private val setup by lazy { frame(0x11, 0x11, 1, CONFIG.toByteArray()) }
    fun initFrame(): ByteString = setup

    fun audio(sequence: Int, pcm: ShortArray, offset: Int, count: Int, last: Boolean): ByteString {
        require(sequence > 1 && count in 1..3200 && offset in 0..pcm.size - count)
        val data = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        data.asShortBuffer().put(pcm, offset, count)
        return frame(if (last) 0x23 else 0x21, 0x01, if (last) -sequence else sequence, data.array())
    }

    private fun frame(type: Int, encoding: Int, sequence: Int, payload: ByteArray): ByteString {
        val buffer = ByteArrayOutputStream()
        GZIPOutputStream(buffer).use { it.write(payload) }
        return ByteBuffer.allocate(12 + buffer.size()).apply {
            put(0x11)
            put(type.toByte())
            put(encoding.toByte())
            put(0)
            putInt(sequence)
            putInt(buffer.size())
            put(buffer.toByteArray())
        }.array().toByteString()
    }

    // 2026-12-20 服务端最后一包由二进制包头标明。分句 definite、文本内容都不可代替尾包。
    // 返回 null 代表已初始化或中间结果，空串代表最后一包无可用文本。
    fun result(bytes: ByteString): String? {
        require(bytes.size in 8..MAX_RESPONSE)
        val buf = bytes.asByteBuffer()
        require(buf.get().toInt() == 0x11)
        val type = buf.get().toInt() and 0xff
        val encoding = buf.get().toInt()
        require(type in 0x90..0x93 && encoding in 0x10..0x11 && buf.get().toInt() == 0)
        if (type and 1 != 0) buf.int
        val size = buf.int
        require(size > 0 && size == buf.remaining())
        val compressed = ByteArray(size).also { buf.get(it) }
        val payload = if (encoding == 0x11) inflate(compressed) else compressed
        val body = JSONObject(payload.decodeToString(throwOnInvalidSequence = true))
        require(!body.has("code") || body.optInt("code", -1) == 0)
        // SDK 示例的 is_last_package 来自二进制包头；不按分句 definite 提前提交。
        if (type and 2 == 0) return null
        val result = body.optJSONObject("result") ?: body.optJSONArray("result")
            ?.takeIf { it.length() == 1 }?.optJSONObject(0)
        val text = (result?.opt("text") as? String)?.trim().orEmpty()
        require(text.length <= 1024 && text.none { it.isISOControl() })
        return text
    }

    private fun inflate(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPInputStream(data.inputStream()).use { stream ->
            val block = ByteArray(2048)
            while (true) {
                val n = stream.read(block)
                if (n == -1) break
                require(out.size() + n <= MAX_RESPONSE)
                out.write(block, 0, n)
            }
        }
        return out.toByteArray()
    }
}

package com.voicecontrol.app

/** 暂停等词另有全局含义。只为本次打断保留一句，过期即清。 */
internal class LabInterruption {
    private val until = java.util.concurrent.atomic.AtomicLong(0)
    fun mark(now: Long) { until.set(now + 4000) }
    fun consume(text: String, now: Long) = until.getAndSet(0) > now && LabPolicy.stop(text)
}

/** 在设备上核对原窗口、原控件、原选区。输入框内容不参与远端请求。 */
internal class LabFocus(private val identity: Any, private val window: Int, private val owner: String,
                        private val before: String, private val start: Int, private val end: Int) {
    companion object {
        // 有些验证码框只是普通文本框。只核对控件的名称和提示，不拿已输入的内容做匹配。
        private val secret = Regex(
            """密码|口令|验证码|校验码|动态码|密钥|安全码|支付码|银行卡号|身份证号|password|passwd|passcode|passphrase|apikey|secretkey|verificationcode|securitycode|verifycode|authcode|smscode|onetimecode|cardnumber|pincode|(?:^|[^a-z])(?:pin|otp|cvv|cvc|pwd)(?:[^a-z]|$)""",
            RegexOption.IGNORE_CASE
        )
        fun sensitiveHint(value: CharSequence?): Boolean {
            if (value.isNullOrEmpty()) return false
            if (value.length > 256) return true
            val normalized = value.filterNot { it.isWhitespace() || it == '-' || it == '_' || it.category == CharCategory.FORMAT }
            return secret.containsMatchIn(value) || secret.containsMatchIn(normalized)
        }
    }

    fun matches(node: Any, windowId: Int, packageName: String, content: String, from: Int, to: Int) =
        identity == node && window == windowId && owner == packageName && before == content &&
            start == from && end == to && start in 0..before.length && end in start..before.length
}

/**
 * 本地人声检测器的“输出一段”可能只是到了最大段长。等本段之后的连续安静才结束。
 * 不另开麦、不用音量当作人声。接话时先结算上句，再开始下一句。
 */
internal class LabEndpoint(dictating: Boolean) {
    enum class Event { LISTEN, END, INTERRUPT, DISCARD }
    private val tail = if (dictating) 16 * 420 else 16 * 100
    private var quiet = 0
    private var heard = false
    var ended = false
        private set

    fun accept() {
        heard = true
        quiet = 0
    }
    fun frame(count: Int, speaking: Boolean): Event {
        if (ended) return if (speaking) Event.INTERRUPT else Event.LISTEN
        if (speaking) quiet = 0 else quiet += count
        // 检测器可能短暂认为有人说话，却没有产出有效分段，不能继续发送静音。
        if (!heard) return if (quiet >= 16 * 500) Event.DISCARD else Event.LISTEN
        if (quiet < tail) return Event.LISTEN
        ended = true
        return Event.END
    }
}

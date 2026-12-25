package com.voicecontrol.app

/** 只汇总同一个可点父控件里的证据。允许返回图标旁的未读数，数字本身不能作为返回依据。 */
internal class LabReturnControl {
    var named = false
        private set
    var blocked = false
    val accepted get() = named && !blocked

    fun add(id: String, text: String, description: String) {
        if (id.lowercase() in ids) named = true
        if (LabNavigatorRules.unsafeControl(id, "")) blocked = true
        read(text)
        read(description)
    }

    private fun read(value: String) {
        if (value.isBlank()) return
        if (RecordedBack.described(value)) named = true
        else if (!badge.matches(value.trim())) blocked = true
    }

    companion object {
        const val ID = -1
        const val LABEL = "返回"
        private val ids = setOf("actionbar_up_indicator", "action_bar_up", "actionbar_back",
            "toolbar_back", "back_button", "back_button_container", "nav_back", "navigation_back", "back")
        private val badge = Regex("""[0-9０-９]{1,3}[+＋]?""")
        private val restricted = Regex(
            """支付|付款|收款|转账|银行卡|钱包|确认交易|身份验证|验证身份|登录|结算|收银台|payment|checkout|cashier|transfer|login|(?:^|[_-])pay(?:[_-]|$)""",
            RegexOption.IGNORE_CASE
        )

        fun sensitive(value: CharSequence?): Boolean = !value.isNullOrEmpty() &&
            (LabFocus.sensitiveHint(value) || restricted.containsMatchIn(value))

        // 位置相对当前窗口计算，拒绝整行、正文、屏幕边缘的细条和被裁切的按钮。
        fun inCorner(left: Int, top: Int, width: Int, height: Int, windowWidth: Int, windowHeight: Int): Boolean {
            val short = minOf(windowWidth, windowHeight)
            return width > 0 && height > 0 && left in 0..(windowWidth / 10) && top in 0..(windowHeight / 7) &&
                left + width <= windowWidth / 4 && width <= short / 4 && height <= short / 5 &&
                maxOf(width, height) <= 3 * minOf(width, height)
        }

        fun selected(before: LabNavigator.Screen, current: LabNavigator.Screen): LabNavigator.Target? =
            current.back?.takeIf { before == current && it.id == ID && it.label == LABEL }
    }
}

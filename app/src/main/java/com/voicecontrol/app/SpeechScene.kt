package com.voicecontrol.app

/** 固定听到这一句时的界面和可重复动作。主线程派发补听结果前，再比对一次。 */
internal class SpeechScene(
    val targets: NumberReviewContext.Snapshot?,
    val grid: VoiceGrid.Page?,
    private val page: Any?,
    recent: MotionRepeat?,
    now: Long,
    private val finalReminder: Boolean = false,
) {
    private val motion = recent?.takeIf { it.valid(now, page) }

    fun review(first: String, matcher: CommandMatcher, normal: Boolean) = SpeechReview(
        first, matcher, normal, targets?.targets?.size ?: 0, targets?.sliderNumbers.orEmpty(),
        grid, afterMotion = motion != null, finalReminder = finalReminder,
    )

    fun permits(text: String, currentGrid: VoiceGrid.Page?, currentTargets: NumberReviewContext.Snapshot?,
                currentPage: Any?, latest: Boolean, now: Long, recent: MotionRepeat?,
                lastAction: String?, repeating: Boolean): Boolean {
        if (grid !== currentGrid) return false
        if (MotionRepeat.complete(text)) return motion?.canDispatch(
            now, currentPage, recent, lastAction, repeating, latest) == true
        if (SpokenNumber.parse(text) != null || SpokenNumber.ordinalTap(text) != null ||
            DigitParser.parseBareNumber(text) != null || CommandRouting.extractLongPressNumber(text) != null ||
            SliderControl.spoken(text) != null) {
            return latest && targets != null && targets == currentTargets && page === currentPage
        }
        if (text == "下一个" || text == "下一条") return latest && page != null && page === currentPage
        // 换窗口或手动点过，旧页面上的补听动作不能落到新页面。退出仍优先。
        return text == "退出" || text == "退出会话" || page === currentPage
    }
}

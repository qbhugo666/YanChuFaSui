package com.voicecontrol.app

internal object ScrollPanel {
    // 宽列表和整页列表重合时，两者交集内的手势由 Android 投给前面一层。
    // 分栏或上下并列的多个列表没有唯一目标，沿用页面原有滑动方式。
    fun interior(viewport: NumberBadgeLayout.Bounds, regions: List<NumberBadgeLayout.Bounds>): NumberBadgeLayout.Bounds? {
        val width = viewport.right - viewport.left
        val height = viewport.bottom - viewport.top
        val wide = regions.distinct().filter {
            it.right - it.left >= width * .55f && it.bottom - it.top >= height * .18f
        }
        val inset = wide.filter { it.bottom - it.top < height * .88f }
        return inset.singleOrNull { inner ->
            wide.all { other -> other.left <= inner.left && other.right >= inner.right &&
                other.top <= inner.top && other.bottom >= inner.bottom }
        }
    }
}

package com.voicecontrol.app

/** 浮层中的真实像素位置。无论缩小几次，编号和点击点都由当前子格计算。 */
internal class GridDrawing(
    private val page: VoiceGrid.Page,
    private val width: Int,
    private val height: Int,
    dp: Float,
) {
    val left = page.area.left * width
    val top = page.area.top * height
    val right = page.area.right * width
    val bottom = page.area.bottom * height
    val cellWidth = (right - left) / page.shape.columns
    val cellHeight = (bottom - top) / page.shape.rows
    val side = minOf(cellWidth, cellHeight)

    // 2026-12-16：原先小于 18dp 时将编号搬到对侧，看起来像重新选中了全屏的格子。
    // 小格改用原位描边字。只有小到字形已不足 8 个物理像素时才只画准星和边界。
    val compact = side < 18 * dp
    val corner = side >= 43 * dp
    val textSize = when {
        compact -> minOf(cellWidth * .69f, cellHeight * .83f, 10 * dp)
        corner -> minOf(side * .25f, 14 * dp)
        else -> minOf(side * .54f, 14 * dp)
    }
    val showNumbers = textSize >= 8f
    fun target(number: Int?) = if (number == null || showNumbers) page.target(number) else null
    val half = minOf(textSize * .78f, side * .44f)
    private val inset = half + 3 * dp

    inline fun forEachLabel(draw: (Int, Float, Float, Float, Float) -> Unit) {
        if (!showNumbers) return
        for (n in 1..page.shape.count) {
            val region = page.cell(n)
            val cx = region.x * width
            val cy = region.y * height
            val tx = if (corner) region.left * width + inset else cx
            val ty = when {
                !corner -> cy
                region.top == 0f -> region.bottom * height - inset
                else -> region.top * height + inset
            }
            draw(n, tx, ty, cx, cy)
        }
    }
}

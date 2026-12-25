package com.voicecontrol.app

import android.content.Context
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.util.AttributeSet
import android.widget.LinearLayout
import android.widget.TextView

/** 数字始终靠右，只有默认档带一条较小的附注。 */
internal fun sensitivityLabel(level: Int): CharSequence {
    if (level != RecognitionSensitivity.DEFAULT_LEVEL) return level.toString()
    val prefix = "默认  "
    return SpannableString(prefix + level).apply {
        setSpan(RelativeSizeSpan(14f / 18f), 0, prefix.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}

/** 标题和值放得下就左右排，字号放大时让完整的值落到下一行。 */
internal class SettingLine(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    private val gap = (8 * resources.displayMetrics.density).toInt()

    private val recommended by lazy(LazyThreadSafetyMode.NONE) {
        sensitivityLabel(RecognitionSensitivity.DEFAULT_LEVEL)
    }

    // 操作键有最小触控宽度，提示文字还可能带方向图标，不能只量字宽。
    private fun TextView.fullWidth(label: CharSequence = text): Float =
        maxOf(minimumWidth, minWidth).toFloat().coerceAtLeast(
            Layout.getDesiredWidth(label, paint) + compoundPaddingLeft + compoundPaddingRight
        )

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 外层横排可能先探测基线，此时还没有分配实际宽度。
        if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val title = getChildAt(0) as TextView
        val value = getChildAt(1) as TextView
        // 灵敏度拖动时为最长的推荐说明预留宽度，防止滑轨跳动。
        val valueWidth = value.fullWidth()
        val reserved = if (value.id == R.id.tv_sens_value) {
            maxOf(valueWidth, value.fullWidth(recommended))
        } else valueWidth
        val stacked = title.fullWidth() + gap + reserved >
            MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        orientation = if (stacked) VERTICAL else HORIZONTAL
        gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        val params = title.layoutParams as LayoutParams
        params.width = if (stacked) LayoutParams.MATCH_PARENT else 0
        params.weight = if (stacked) 0f else 1f
        (value.layoutParams as LayoutParams).topMargin = if (stacked) gap / 2 else 0
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

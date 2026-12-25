package com.voicecontrol.app

import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.CheckedTextView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView

internal object SessionTimeDialog {
    private enum class Mode { CONTINUOUS, DEFAULT, CUSTOM }

    fun load(prefs: SharedPreferences): List<Int> = SessionTiming.decode(runCatching {
        prefs.getString(SessionTiming.PREF_CONFIRMATIONS, null)
    }.getOrNull())

    fun summary(points: List<Int>): String = when {
        points.isEmpty() -> "连续 ${SessionTiming.MAX_MINUTES} 分钟"
        points == SessionTiming.DEFAULT_CONFIRMATIONS -> "每 5 分钟确认"
        else -> "自定义 · ${points.size} 次确认"
    }

    fun show(context: Context, prefs: SharedPreferences, onSaved: (List<Int>) -> Unit) {
        val saved = load(prefs)
        val seen = prefs.getBoolean(SessionTiming.PREF_REMINDER_SEEN, false)
        val limit = SessionTiming.MAX_MINUTES
        val customPoints = if (saved == SessionTiming.DEFAULT_CONFIRMATIONS) mutableSetOf() else saved.toMutableSet()
        var mode = when {
            saved.isEmpty() -> Mode.CONTINUOUS
            saved == SessionTiming.DEFAULT_CONFIRMATIONS -> Mode.DEFAULT
            else -> Mode.CUSTOM
        }
        var confirming = false

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_session_time)
        dialog.setCanceledOnTouchOutside(true)
        val primary = context.getColor(R.color.text_primary)
        val tint = context.getColor(R.color.session_tint_text)
        val selectedSurface = context.getColor(R.color.session_tint_surface)
        val neutralSurface = context.getColor(R.color.btn_gray)
        val modeGroup = dialog.findViewById<RadioGroup>(R.id.session_time_modes)
        val custom = dialog.findViewById<LinearLayout>(R.id.session_time_custom)
        val minutes = dialog.findViewById<LinearLayout>(R.id.session_time_minutes)
        val segments = dialog.findViewById<LinearLayout>(R.id.session_time_segments)
        val description = dialog.findViewById<TextView>(R.id.tv_session_summary)
        val notice = dialog.findViewById<TextView>(R.id.tv_session_notice)
        val save = dialog.findViewById<TextView>(R.id.btn_session_save)
        dialog.findViewById<TextView>(R.id.tv_session_cap).text = context.getString(R.string.session_round_cap, limit)
        dialog.findViewById<View>(R.id.session_time_summary).background = rounded(context, selectedSurface, 16)
        notice.background = rounded(context, context.getColor(R.color.session_notice_surface), 12)
        save.background = RippleDrawable(
            ColorStateList.valueOf(0x26FFFFFF),
            rounded(context, context.getColor(R.color.accent_brand_pressed), 24),
            null,
        )

        val options = mapOf(
            Mode.CONTINUOUS to "连续 $limit 分钟",
            Mode.DEFAULT to "每 5 分钟确认",
            Mode.CUSTOM to "自定义确认时间",
        ).mapValues { (_, title) ->
            RadioButton(context).apply {
                id = View.generateViewId()
                text = title
                setTextColor(primary)
                textSize = 15f
                buttonDrawable = null
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(context, 48)
                setPadding(dp(context, 10), dp(context, 5), dp(context, 10), dp(context, 5))
                setBackgroundResource(R.drawable.row_press)
                modeGroup.addView(this, RadioGroup.LayoutParams(-1, -2))
            }
        }
        val cells = mutableMapOf<Int, CheckedTextView>()
        for (rowMinutes in (1 until limit).chunked(4)) {
            val row = LinearLayout(context)
            minutes.addView(row, LinearLayout.LayoutParams(-1, -2))
            for (minute in rowMinutes) {
                val cell = CheckedTextView(context).apply {
                    text = minute.toString()
                    textSize = 15f
                    contentDescription = "第 $minute 分钟确认"
                    gravity = Gravity.CENTER
                    minHeight = dp(context, 48)
                    stateListAnimator = android.animation.AnimatorInflater.loadStateListAnimator(context, R.animator.press_icon)
                    isFocusable = true
                    checkMarkDrawable = null
                    background = null
                }
                cells[minute] = cell
                row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    setMargins(dp(context, 3), dp(context, 3), dp(context, 3), dp(context, 3))
                })
            }
        }

        fun chosenPoints() = when (mode) {
            Mode.CONTINUOUS -> emptyList()
            Mode.DEFAULT -> SessionTiming.DEFAULT_CONFIRMATIONS
            Mode.CUSTOM -> customPoints.sorted()
        }
        fun render() {
            val chosen = chosenPoints()
            description.text = when {
                chosen.isEmpty() -> "中途无需说「继续」"
                chosen.size <= 6 -> "第 ${chosen.joinToString("、")} 分钟到点前提醒"
                else -> "共 ${chosen.size} 个确认时间"
            }
            // 只增减有变化的分段，逐次点选时复用原来的进度条。
            val segmentLengths = SessionTiming.segmentMinutes(chosen)
            while (segments.childCount > segmentLengths.size) segments.removeViewAt(segments.childCount - 1)
            segmentLengths.forEachIndexed { index, length ->
                val segment = segments.getChildAt(index) ?: View(context).also {
                    it.background = rounded(context, tint, 3)
                    it.alpha = if (index % 2 == 0) 0.9f else 0.55f
                    segments.addView(it, LinearLayout.LayoutParams(0, -1))
                }
                val params = segment.layoutParams as LinearLayout.LayoutParams
                val gap = if (index < segmentLengths.lastIndex) dp(context, 2) else 0
                if (params.weight != length.toFloat() || params.marginEnd != gap) {
                    params.weight = length.toFloat()
                    params.marginEnd = gap
                    segment.layoutParams = params
                }
            }
            options.forEach { (key, button) ->
                if (button.isSelected == (key == mode) && button.compoundDrawablesRelative[2] != null) return@forEach
                button.isSelected = key == mode
                button.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0,
                    if (key == mode) R.drawable.ic_radio_on else R.drawable.ic_radio_off, 0)
            }
            custom.visibility = if (mode == Mode.CUSTOM) View.VISIBLE else View.GONE
            if (mode == Mode.CUSTOM) {
                cells.forEach { (minute, cell) ->
                    val checked = minute in customPoints
                    if (cell.isChecked != checked || cell.background == null) {
                        cell.isChecked = checked
                        cell.setTextColor(if (checked) tint else primary)
                        cell.background = rounded(context, if (checked) selectedSurface else neutralSurface, 12)
                            .apply { if (checked) setStroke(dp(context, 1), tint) }
                    }
                }
            }
            notice.visibility = if (confirming) View.VISIBLE else View.GONE
            save.text = if (confirming) "确认保存" else "保存"
        }

        modeGroup.check(options.getValue(mode).id)
        modeGroup.setOnCheckedChangeListener { _, id ->
            mode = options.entries.firstOrNull { it.value.id == id }?.key ?: return@setOnCheckedChangeListener
            confirming = false
            render()
        }
        cells.forEach { (minute, cell) ->
            cell.setOnClickListener {
                if (!customPoints.add(minute)) customPoints.remove(minute)
                confirming = false
                render()
            }
        }
        dialog.findViewById<View>(R.id.btn_session_cancel).setOnClickListener { dialog.dismiss() }
        save.setOnClickListener {
            val chosen = chosenPoints()
            if (chosen == saved) {
                dialog.dismiss()
            } else if (!seen && !confirming) {
                confirming = true
                render()
            } else {
                prefs.edit().putString(SessionTiming.PREF_CONFIRMATIONS, chosen.joinToString(","))
                    .putBoolean(SessionTiming.PREF_REMINDER_SEEN, true).apply()
                onSaved(chosen)
                dialog.dismiss()
            }
        }
        render()
        dialog.showPanel()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val width = minOf((context.resources.displayMetrics.widthPixels * 0.9f).toInt(), dp(context, 460))
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(context: Context, color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(context, radius).toFloat()
    }
}

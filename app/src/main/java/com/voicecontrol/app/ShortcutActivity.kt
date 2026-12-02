package com.voicecontrol.app

import android.app.AlertDialog
import android.content.pm.LauncherApps
import android.view.View
import android.graphics.Typeface
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

internal class ShortcutActivity : ThemedActivity() {
    private val store by lazy { ShortcutStore(this) }
    private lateinit var body: LinearLayout
    private fun dp(n: Int) = (resources.displayMetrics.density * n + 0.5f).toInt()

    private var editing = false
    private lateinit var group: NeuCardView
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_shortcuts)
        body = findViewById(R.id.shortcut_body)
        editing = savedInstanceState?.getBoolean("editing") ?: (store.draft != null)
        findViewById<View>(R.id.btn_back).setOnClickListener { onBackPressed() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("editing", editing)
    }
    override fun onBackPressed() {
        if (editing) { editing = false; render() } else super.onBackPressed()
    }
    private fun section() {
        group = layoutInflater.inflate(R.layout.shortcut_section, body, false) as NeuCardView
        body.addView(group)
    }
    override fun onResume() {
        super.onResume()
        VoiceControlService.shortcuts?.finishDemo(false)
        render()
    }

    private fun text(value: String, title: Boolean = false) {
        group.addView(TextView(this).apply {
            text = value
            textSize = if (title) 24f else 15f
            setTextColor(getColor(if (title) R.color.text_primary else R.color.text_secondary))
            if (title) setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        })
    }
    private fun button(value: String, primary: Boolean = false, action: () -> Unit) {
        group.addView(actionButton(value, if (primary) Style.ACCENT else Style.ROW, action))
    }

    private enum class Style(val ink: Int, val fill: Int) {
        ROW(R.color.text_primary, R.color.neu_bg),
        ACCENT(R.color.session_tint_text, R.color.session_tint_surface),
        NEUTRAL(R.color.text_primary, R.color.btn_gray),
        DISCARD(R.color.shortcut_discard_text, R.color.shortcut_discard_surface)
    }

    private fun actionButton(value: String, style: Style, action: () -> Unit) =
        Button(this).apply {
            text = value
            isAllCaps = false
            minHeight = dp(48)
            textSize = 16f
            setTextColor(getColor(style.ink))
            gravity = if (style == Style.ROW) android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START else android.view.Gravity.CENTER
            val sides = dp(if (style == Style.ROW) 16 else 10)
            setPadding(sides, dp(8), sides, dp(8))
            val shape = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(getColor(style.fill))
            }
            background = RippleDrawable(ColorStateList.valueOf(0x26888888), shape, null)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) }
            setOnClickListener { action() }
        }

    private fun actions(vararg buttons: Button) {
        val stacked = resources.configuration.fontScale > 1.3f || resources.configuration.screenWidthDp < 340
        val row = LinearLayout(this).apply {
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            isBaselineAligned = false
        }
        buttons.forEachIndexed { index, button ->
            val params = if (stacked) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(0, -2, 1f)
            if (index > 0 && stacked) params.topMargin = dp(8)
            if (index > 0 && !stacked) params.marginStart = dp(8)
            row.addView(button, params)
        }
        group.addView(row)
    }
    private fun message(value: String) = Toast.makeText(this, value, Toast.LENGTH_LONG).show()
    private fun change(s: VoiceShortcut) { store.draft = s; editing = true; render() }
    private fun input(title: String, hint: String, ok: (String) -> Unit) {
        val field = EditText(this).apply { setSingleLine(); this.hint = hint }
        AlertDialog.Builder(this).setTitle(title).setView(field).setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ -> ok(field.text.toString().trim()) }.show()
    }
    private fun confirm(title: String, action: () -> Unit) {
        AlertDialog.Builder(this).setMessage(title).setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ -> action() }.show()
    }

    private fun render() {
        body.removeAllViews()
        val s = store.draft.takeIf { editing }
        findViewById<TextView>(R.id.shortcut_heading).text = s?.name?.ifBlank { "新建快捷操作" } ?: "快捷操作"
        section()
        if (s == null) {
            text("录一遍常用操作，以后说「执行」加口令名称就能重做。")
            val draft = store.draft
            if (draft != null && draft.name.isNotBlank()) text("草稿 · ${draft.name}")
            if (draft == null) actions(actionButton("新建快捷操作", Style.ACCENT) { create() })
            else actions(
                actionButton("继续上次录制", Style.ACCENT) { change(draft) },
                actionButton("新建快捷操作", Style.NEUTRAL) {
                    confirm("新建会替换未保存的草稿，继续吗？") { create() }
                }
            )
            if (store.names().isNotEmpty()) { section(); text("已保存") }
            for (name in store.names()) button(name) {
                val saved = store.get(name) ?: return@button
                if (draft == null || draft == saved) change(saved)
                else confirm("打开会替换未保存的草稿，继续吗？") { change(saved) }
            }
            return
        }
        if (s.name.isNotBlank()) text("语音口令　执行${s.name}")
        button("起点　${s.app.ifBlank { "当前位置" }}") { chooseStart(s) }
        button(if (s.steps.isEmpty()) "开始示范" else "继续示范", primary = true) {
            if (VoiceControlService.shortcuts?.beginDemo(s) != true) message("请确认无障碍服务已开启")
            else if (s.component.isEmpty()) moveTaskToBack(true)
        }
        text("到目标页面后，点或说「开始录制」。手点和语音可以交替用。要记住一次拖动的起点和终点，点「定点手势」。")
        section()
        text("已录步骤 · ${s.steps.size}")
        for ((index, step) in s.steps.withIndex()) button("${index + 1}　${step.title()}") { editStep(s, index) }
        val saveButton = actionButton("保存快捷操作", Style.ACCENT) {
            if (s.name.isNotBlank()) save(s) else input("给语音口令起名", "例如：看看动态") { name ->
                if (VoiceShortcut.validName(name) && store.get(name) == null) save(s.copy(name = name))
                else message("请用 1 到 24 个文字或数字，避开已有口令和「退出」")
            }
        }
        saveButton.isEnabled = s.steps.isNotEmpty() || s.component.isNotEmpty()
        if (!saveButton.isEnabled) saveButton.alpha = 0.5f
        actions(actionButton("放弃编辑", Style.DISCARD) {
            confirm("放弃这份草稿？") { store.draft = null; editing = false; render() }
        }, saveButton)
        if (s.name.isNotBlank() && store.get(s.name) != null) {
            section()
            actions(actionButton("删除已保存的快捷操作", Style.DISCARD) {
                confirm("删除「${s.name}」？") { store.remove(s.name); store.draft = null; editing = false; render() }
            })
        }
    }

    private fun editStep(s: VoiceShortcut, index: Int) {
        val options = buildList {

            if (index > 0) add("上移一步")
            if (index < s.steps.lastIndex) add("下移一步")
            add("删除这步")
        }
        AlertDialog.Builder(this).setTitle(s.steps[index].title()).setItems(options.toTypedArray()) { _, i ->
            val steps = s.steps.toMutableList()
            when (options[i]) {
                "上移一步" -> java.util.Collections.swap(steps, index, index - 1)
                "下移一步" -> java.util.Collections.swap(steps, index, index + 1)
                else -> steps.removeAt(index)
            }
            change(s.copy(steps = steps))
        }.show()
    }

    private fun create() { change(VoiceShortcut("", "", "")) }

    private fun save(s: VoiceShortcut) {
        store.save(s)
        editing = false
        render()
        message("已保存，说「执行${s.name}」即可运行")
    }

    private fun chooseStart(s: VoiceShortcut) {
        AlertDialog.Builder(this).setTitle("执行时从哪里开始").setItems(arrayOf("当前位置", "桌面", "指定应用")) { _, i ->
            when (i) {
                0 -> change(s.withStart("", ""))
                1 -> change(s.withStart("桌面", VoiceShortcut.HOME))
                2 -> {
                    val entries = getSystemService(LauncherApps::class.java)
                        .getActivityList(null, android.os.Process.myUserHandle()).sortedBy { it.label.toString() }
                    AlertDialog.Builder(this).setTitle("选择起始应用").setItems(entries.map { it.label }.toTypedArray()) { _, n ->
                        val entry = entries[n]
                        change(s.withStart(entry.label.toString(), entry.componentName.flattenToString()))
                    }.show()
                }
            }
        }.show()
    }
}

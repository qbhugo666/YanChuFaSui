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
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast

internal class ShortcutActivity : ThemedActivity() {
    private val store by lazy { ShortcutStore(this) }
    private lateinit var body: LinearLayout
    private fun dp(n: Int) = (resources.displayMetrics.density * n + 0.5f).toInt()

    private var editing = false
    private var renderedEditor: Boolean? = null
    private lateinit var group: NeuCardView
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_shortcuts)
        findViewById<ScrollView>(R.id.shortcut_scroll).bindHeaderEdge(findViewById(R.id.scroll_edge))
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

    private fun label(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(getColor(color))
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private fun heading(value: String) {
        body.addView(label(value, 14f, R.color.panel_note).apply {
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = .03f
            setPadding(dp(31), dp(8), dp(31), 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        })
    }

    private fun hint(value: String) {
        body.addView(label(value, 14f, R.color.panel_note).apply {
            setPadding(dp(31), dp(8), dp(31), dp(6))
        })
    }

    private fun divider() {
        group.addView(View(this).apply { setBackgroundColor(getColor(R.color.panel_line)) },
            LinearLayout.LayoutParams(-1, 1).apply { setMargins(dp(12), 0, dp(12), 0) })
    }

    private fun detailRow(title: String, detail: String = "", number: Int? = null,
                          more: Button? = null, onClick: () -> Unit) {
        if (group.childCount > 0) divider()
        val row = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        val target = LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(12), dp(12), dp(8), dp(12))
            setBackgroundResource(R.drawable.row_press)
            isFocusable = true
            contentDescription = title
            setOnClickListener { onClick() }
        }
        if (number != null) {
            target.addView(label(number.toString(), 14f, R.color.session_tint_text).apply {
                gravity = android.view.Gravity.CENTER
                minWidth = dp(32)
                minHeight = dp(32)
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(getColor(R.color.session_tint_surface))
                }
            }, LinearLayout.LayoutParams(-2,-2).apply { marginEnd = dp(12) })
        }
        val lines = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(title, 17f, R.color.text_primary).apply {
                if (number == null) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            if (detail.isNotEmpty()) addView(label(detail, 14f, R.color.panel_note).apply {
                setPadding(0, dp(3), 0, 0)
            })
        }
        target.addView(lines, LinearLayout.LayoutParams(0,-2,1f))
        if (more == null) target.addView(ImageView(this).apply { setImageResource(R.drawable.ic_chevron) })
        row.addView(target, LinearLayout.LayoutParams(0,-2,1f))
        more?.let { row.addView(it, LinearLayout.LayoutParams(dp(48),dp(48))) }
        group.addView(row)
    }

    private enum class Style(val ink: Int, val fill: Int) {
        ACCENT(android.R.color.white, R.color.button_blue),
        NEUTRAL(R.color.session_tint_text, R.color.session_tint_surface),
        MORE(R.color.panel_note, R.color.panel_face)
    }

    private fun actionButton(value: String, style: Style, action: () -> Unit) =
        Button(this).apply {
            text = value
            isAllCaps = false
            minHeight = dp(52)
            textSize = if (style == Style.MORE) 21f else 16f
            setTextColor(getColor(style.ink))
            gravity = android.view.Gravity.CENTER
            val sides = dp(8)
            setPadding(sides, dp(8), sides, dp(8))
            val shape = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(getColor(style.fill))
            }
            background = RippleDrawable(ColorStateList.valueOf(0x26888888), shape, null)
            stateListAnimator = android.animation.AnimatorInflater.loadStateListAnimator(context, R.animator.press_button)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) }
            setOnClickListener { action() }
        }

    private fun actions(vararg buttons: Button) {
        val stacked = resources.configuration.fontScale > 1.3f || resources.configuration.screenWidthDp < 340
        val insideScroll = resources.configuration.screenHeightDp < 480 || resources.configuration.fontScale > 1.6f
        val row = LinearLayout(this).apply {
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            val inset = dp(if (insideScroll) 13 else 8)
            setPadding(inset, dp(8), inset, dp(8))
            isBaselineAligned = false
        }
        buttons.forEachIndexed { index, button ->
            val params = if (stacked) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(0, -2, 1f)
            if (index > 0 && stacked) params.topMargin = dp(8)
            if (index > 0 && !stacked) params.marginStart = dp(8)
            row.addView(button, params)
        }
        val footer = findViewById<LinearLayout>(R.id.shortcut_footer)
        if (insideScroll) body.addView(row) else footer.addView(row)
    }
    private fun message(value: String) = Toast.makeText(this, value, Toast.LENGTH_LONG).show()
    private fun change(s: VoiceShortcut) { store.draft = s; editing = true; render() }
    private fun editName(initial: String, applyName: (String) -> String?) {
        val field = EditText(this).apply {
            setSingleLine()
            hint = "例如：看看动态"
            setText(initial)
            selectAll()
        }
        val dialog = AlertDialog.Builder(this).setTitle(if (initial.isEmpty()) "给语音口令起名" else "修改口令")
            .setView(field).setNegativeButton("取消", null).setPositiveButton("保存", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val error = applyName(field.text.toString().trim())
                if (error == null) dialog.dismiss() else field.error = error
            }
        }
        dialog.show()
    }
    private fun rename(name: String) = editName(name) { next ->
        store.rename(name, next).also { if (it == null) render() }
    }

    private fun savedRow(name: String, draft: VoiceShortcut?) {
        val more = actionButton("⋯", Style.MORE) { }
        more.contentDescription = "$name，更多操作"
        more.setOnClickListener {
            PopupMenu(this, more).apply {
                menu.add("修改口令").setOnMenuItemClickListener { rename(name); true }
            }.show()
        }
        detailRow(name, "说「执行$name」", more = more) {
            val saved = store.get(name) ?: return@detailRow
            if (draft == null || draft == saved) change(saved)
            else confirm("打开会替换未保存的草稿，继续吗？") { change(saved) }
        }
    }

    private fun confirm(title: String, action: () -> Unit) {
        AlertDialog.Builder(this).setMessage(title).setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ -> action() }.show()
    }

    private fun render() {
        body.removeAllViews()
        findViewById<LinearLayout>(R.id.shortcut_footer).removeAllViews()
        val s = store.draft.takeIf { editing }
        val editor = s != null
        body.revealContent(renderedEditor != null && renderedEditor != editor, if (editor) 1 else -1)
        renderedEditor = editor
        val headingView = findViewById<TextView>(R.id.shortcut_heading)
        val title = s?.name?.ifBlank { "新建快捷操作" } ?: "快捷操作"
        if (headingView.text.toString() != title) findViewById<ScrollView>(R.id.shortcut_scroll).scrollTo(0, 0)
        headingView.text = title
        val menu = findViewById<Button>(R.id.shortcut_more)
        menu.visibility = if (s == null) View.GONE else View.VISIBLE
        if (s == null) {
            renderList(store.draft)
            return
        }
        menu.setOnClickListener { editMenu(menu, s) }
        section()
        if (s.name.isNotBlank()) detailRow("语音口令", "执行${s.name}") { rename(s.name) }
        val start = s.app.ifBlank { if (s.autoStart) "自动记住起始应用" else "当前页面" }
        detailRow("执行起点", start) { chooseStart(s) }

        val empty = s.steps.isEmpty()
        heading(if (empty) "录制步骤" else "已录步骤 · ${s.steps.size}")
        if (empty) {
            section()
            group.addView(label("点「开始示范」后，先到目标页面，再点或说「开始录制」。", 16f, R.color.text_primary).apply {
                setPadding(dp(14), dp(16), dp(14), dp(16))
            })
        } else {
            section()
            s.steps.forEachIndexed { index, step ->
                detailRow(step.title(), number = index + 1) { editStep(s, index) }
            }
            hint("点步骤可调整顺序或删除。")
        }
        hint("拖动步数可移动录制条。需要精确拖动时，点「精准手势」。")
        val record = actionButton(if (empty) "开始示范" else "继续示范",
            if (empty) Style.ACCENT else Style.NEUTRAL) { begin(s) }
        if (empty && s.component.isEmpty()) {
            actions(record)
        } else {
            actions(record, actionButton("保存快捷操作", if (empty) Style.NEUTRAL else Style.ACCENT) {
                if (s.name.isNotBlank()) save(s) else editName("") { name ->
                    store.nameError(name).also { if (it == null) save(s.copy(name = name)) }
                }
            })
        }
    }

    private fun begin(s: VoiceShortcut) {
        if (VoiceControlService.shortcuts?.beginDemo(s) != true) message("请确认无障碍服务已开启")
        else if (s.component.isEmpty()) moveTaskToBack(true)
    }

    private fun renderList(draft: VoiceShortcut?) {
        if (draft != null) {
            heading("未完成")
            section()
            detailRow(draft.name.ifBlank { "未命名草稿" }, "已录 ${draft.steps.size} 步 · 继续编辑") { change(draft) }
        }
        val names = store.names()
        if (names.isNotEmpty()) {
            heading("已保存 · ${names.size}")
            section()
            names.forEach { savedRow(it, draft) }
        } else if (draft == null) {
            heading("把常用操作录成一句口令")
            hint("例如，录下打开微信、点发现、进朋友圈的步骤，保存为「看朋友圈」。")
            section()
            group.addView(label("说「执行看朋友圈」", 18f, R.color.session_tint_text).apply {
                setPadding(dp(14), dp(18), dp(14), dp(18))
            })
        }
        actions(actionButton("新建快捷操作", Style.ACCENT) {
            if (draft == null) create()
            else confirm("新建会替换未保存的草稿，继续吗？") { create() }
        })
    }

    private fun editMenu(anchor: View, s: VoiceShortcut) {
        PopupMenu(this, anchor).apply {
            if (s.name.isNotBlank()) menu.add("修改口令").setOnMenuItemClickListener { rename(s.name); true }
            menu.add("放弃编辑").setOnMenuItemClickListener {
                confirm("放弃这份草稿？") { store.draft = null; editing = false; render() }
                true
            }
            if (s.name.isNotBlank() && store.get(s.name) != null) {
                menu.add("删除快捷操作").setOnMenuItemClickListener {
                    confirm("删除「${s.name}」？") {
                        store.remove(s.name)
                        store.draft = null
                        editing = false
                        render()
                    }
                    true
                }
            }
        }.show()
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

    private fun create() { change(VoiceShortcut("", "", "", autoStart = true)) }

    private fun save(s: VoiceShortcut) {
        store.save(s)
        editing = false
        render()
        message("已保存，说「执行${s.name}」即可运行")
    }

    private fun chooseStart(s: VoiceShortcut) {
        AlertDialog.Builder(this).setTitle("执行时从哪里开始").setItems(arrayOf("自动记住起始应用", "当前页面", "桌面", "指定应用")) { _, i ->
            when (i) {
                0 -> change(s.withStart("", "").copy(autoStart = true))
                1 -> change(s.withStart("", ""))
                2 -> change(s.withStart("桌面", VoiceShortcut.HOME))
                3 -> {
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

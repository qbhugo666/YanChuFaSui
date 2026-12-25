package com.voicecontrol.app

import android.app.Dialog
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** 保留完整口令表；分类只影响当前说明窗口，不切换识别模式。 */
internal class CommandGuide(
    dialog: Dialog,
    sections: List<Pair<String, List<Pair<String, String>>>>
) : BaseAdapter() {
    private data class Row(val topic: String, val heading: String?, val command: String, val note: String)

    private val rows = sections.flatMap { (title, examples) ->
        val topic = when (title) {
            "点击屏幕内容", "编号与网格", "长按操作" -> "点击"
            "文字输入" -> "输入"
            "设备控制", "结束会话", "使用说明" -> "系统"
            else -> "操作"
        }
        examples.mapIndexed { index, (command, note) ->
            Row(topic, title.takeIf { index == 0 }, command, note)
        }
    }
    private var visible = rows
    private val list = dialog.findViewById<ListView>(R.id.help_scroll)

    init {
        list.adapter = this
        val tabs = dialog.findViewById<LinearLayout>(R.id.help_topics)
        val keys = listOf("全部", "操作", "点击", "输入", "系统")
        fun select(index: Int) {
            for (i in 0 until tabs.childCount) {
                val tab = tabs.getChildAt(i) as TextView
                tab.isSelected = i == index
                tab.setTextColor(tab.context.getColor(if (i == index) R.color.session_tint_text else R.color.text_secondary))
            }
            visible = if (index == 0) rows else rows.filter { it.topic == keys[index] }
            notifyDataSetChanged()
            list.setSelection(0)
            list.revealContent(true)
        }
        keys.forEachIndexed { index, name ->
            val tab = dialog.layoutInflater.inflate(R.layout.help_topic, tabs, false) as TextView
            tab.text = name
            tab.setOnClickListener { select(index) }
            tabs.addView(tab)
        }
        select(0)
    }

    override fun getCount() = visible.size
    override fun getItemId(position: Int) = position.toLong()
    override fun getItem(position: Int): Any = visible[position]
    override fun areAllItemsEnabled() = false
    override fun isEnabled(position: Int) = false

    override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
        val row = recycled ?: android.view.LayoutInflater.from(parent.context).inflate(R.layout.item_help, parent, false)
        val item = visible[position]
        row.findViewById<TextView>(R.id.help_section).apply {
            visibility = if (item.heading == null) View.GONE else View.VISIBLE
            text = item.heading
        }
        row.findViewById<TextView>(R.id.help_phrase).text = item.command
        row.findViewById<TextView>(R.id.help_note).text = item.note
        return row
    }
}

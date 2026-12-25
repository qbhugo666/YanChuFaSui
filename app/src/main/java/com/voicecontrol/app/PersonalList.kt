package com.voicecontrol.app

import android.app.AlertDialog
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView

/** 词典和自定义指令共用列表，始终按本次展示的词条确认删除。 */
internal class PersonalList(
    private val list: ListView,
    empty: View,
    private val remove: (String) -> Unit
) : BaseAdapter() {
    data class Item(val phrase: String, val action: String? = null)

    private var items = emptyList<Item>()

    init {
        list.emptyView = empty
        list.adapter = this
        list.setOnItemClickListener { _, _, position, _ ->
            val item = items.getOrNull(position) ?: return@setOnItemClickListener
            val binding = item.action
            AlertDialog.Builder(list.context)
                .setTitle(if (binding == null) "删除常用词？" else "删除这条绑定？")
                .setMessage(if (binding == null) "「${item.phrase}」\n删除后下次会话起不再优先识别"
                    else "「${item.phrase}」→ $binding\n删除后立即失效")
                .setPositiveButton("删除") { _, _ -> remove(item.phrase) }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    fun submit(newItems: List<Item>) {
        if (items == newItems) return
        items = newItems
        notifyDataSetChanged()
    }

    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
        val row = recycled ?: LayoutInflater.from(parent.context).inflate(R.layout.item_personal, parent, false)
        val item = getItem(position)
        row.findViewById<TextView>(R.id.personal_phrase).text = item.phrase
        row.findViewById<TextView>(R.id.personal_action).apply {
            text = item.action?.let { "执行：$it" }
            visibility = if (item.action == null) View.GONE else View.VISIBLE
        }
        return row
    }
}

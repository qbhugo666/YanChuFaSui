package com.voicecontrol.app

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.lang.ref.WeakReference
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 使用记录页（v0.31.0）：显示最近执行的命令（时间+结果文本）。
 * 数据来自 UsageLog（SessionState.lastMatch 中央挂钩），零新依赖，代码动态生成行。
 */
class UsageActivity : ThemedActivity() {
    private val exportWorker = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue()) { work ->
        Thread(work, "feedback-export")
    }
    private val exportTask = FeedbackExportTask<FeedbackReport>(
        exportWorker,
        Executor { Handler(Looper.getMainLooper()).post(it) },
        FeedbackFiles::discard,
    )
    private lateinit var reportBuilder: FeedbackReportBuilder
    private var pageStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UsageLog.init(applicationContext)
        reportBuilder = FeedbackReportBuilder(applicationContext)
        val builder = reportBuilder
        exportWorker.execute { runCatching { builder.pruneFiles() } }
        setContentView(R.layout.activity_usage)

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }

        findViewById<View>(R.id.btn_clear).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("清空使用记录")
                .setMessage("确定要清空全部记录吗？")
                .setPositiveButton("清空") { _, _ ->
                    cancelExport()
                    UsageLog.clear()
                    render()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        // 导出反馈（v0.36.0）：版本/设备/使用记录/应用日志 打包成文本，走系统分享发给开发者
        findViewById<View>(R.id.btn_export).setOnClickListener {
            val owner = WeakReference(this)
            val started = exportTask.start(builder::build) { result ->
                owner.get()?.let { activity ->
                    activity.findViewById<View>(R.id.btn_export).isEnabled = true
                    if (activity.pageStarted && !activity.isFinishing && !activity.isDestroyed) {
                        activity.deliverReport(result)
                    }
                }
            }
            if (started) findViewById<View>(R.id.btn_export).isEnabled = false
        }

        render()
    }

    override fun onStart() {
        super.onStart()
        pageStarted = true
    }

    override fun onStop() {
        pageStarted = false
        cancelExport()
        super.onStop()
    }

    override fun onDestroy() {
        exportTask.close()
        super.onDestroy()
    }

    private fun cancelExport() {
        exportTask.cancel()
        findViewById<View>(R.id.btn_export).isEnabled = true
    }

    private fun deliverReport(result: Result<FeedbackReport>) {
        result.onSuccess { report ->
            runCatching {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "言出法随 问题反馈")
                    val file = report.attachment
                    if (file != null) {
                        val uri = android.net.Uri.Builder().scheme("content").authority("$packageName.feedback").appendPath(file.name).build()
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_TEXT, "言出法随完整反馈见附件（含使用记录和诊断信息，不含录音）")
                        clipData = android.content.ClipData.newRawUri("问题反馈", uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } else putExtra(Intent.EXTRA_TEXT, report.text)
                }
                startActivity(Intent.createChooser(send, "把反馈信息发送给开发者"))
            }.onFailure {
                exportWorker.execute { FeedbackFiles.discard(report) }
                showExportFailure()
            }
        }.onFailure { showExportFailure() }
    }

    private fun showExportFailure() {
        Toast.makeText(this, "打不开分享，请稍后再试", Toast.LENGTH_SHORT).show()
    }

    private fun render() {
        val entries = UsageLog.all().asReversed()
        findViewById<TextView>(R.id.usage_count).text = "最近 48 小时 · ${entries.size} 条"
        findViewById<ListView>(R.id.usage_container).apply {
            emptyView = this@UsageActivity.findViewById(R.id.list_empty)
            adapter = RecordAdapter(entries)
        }
    }

    private inner class RecordAdapter(private val entries: List<UsageLog.Entry>) : BaseAdapter() {
        private val displays = arrayOfNulls<UsagePresentation>(entries.size)
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = false

        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val row = recycled ?: layoutInflater.inflate(R.layout.item_usage, parent, false)
            val e = getItem(position)
            val display = displays[position] ?: UsagePresentation.from(e).also { displays[position] = it }
            row.findViewById<TextView>(R.id.usage_time).text = UsageLog.timeLabel(e.time)
            row.findViewById<TextView>(R.id.usage_status).apply {
                val failed = display.state == UsagePresentation.State.FAILED
                text = display.state.label
                visibility = if (display.state.label == null) View.GONE else View.VISIBLE
                setTextColor(getColor(if (failed) R.color.usage_failed_ink else R.color.usage_missed_ink))
                backgroundTintList = getColorStateList(if (failed) R.color.usage_failed_surface else R.color.usage_missed_surface)
            }
            row.findViewById<TextView>(R.id.usage_result).apply {
                text = display.title
                visibility = if (display.title == null) View.GONE else View.VISIBLE
                val normal = display.state == UsagePresentation.State.NORMAL
                setTextColor(getColor(if (normal) R.color.text_primary else R.color.text_secondary))
                setTypeface(null, if (normal) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            }
            row.detail(R.id.usage_heard, e.heard.takeIf { it.isNotBlank() }?.let { "机器听到：${FeedbackText.plain(it).ifBlank { "表情" }}" })
            row.detail(R.id.usage_review, when {
                e.decisionLabel.isNotBlank() -> "二审：${AudioDecisionRouting.displayLabel(e.decisionLabel, e.audioDecision)}"
                e.audioDecision.isNotBlank() -> "增强识别：${e.audioDecision}"
                else -> null
            })
            val intent = if (e.uid.isNotBlank() && e.heard.isNotBlank()) {
                SpeechAudit.intentLabel(e.confirmedIntent)?.let { label ->
                    val effect = SpeechAudit.ObservedEffect.entries.firstOrNull { it.name == e.observedEffect }?.label
                    "我的本意：$label${effect?.let { " · $it" }.orEmpty()}"
                }
            } else null
            row.detail(R.id.usage_intent, intent)
            return row
        }

        // 复用行时同时重置内容和可见性，不让上一条的二审信息留在下一条上。
        private fun View.detail(id: Int, value: String?) {
            findViewById<TextView>(id).apply {
                text = value?.let(FeedbackText::plain)
                visibility = if (value == null) View.GONE else View.VISIBLE
            }
        }
    }
}

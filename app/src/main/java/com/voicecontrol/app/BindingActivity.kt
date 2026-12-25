package com.voicecontrol.app

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 自定义说法页（v0.39.0）：把用户自己的说法绑定到既有动作，全程语音录入、零打字。
 * 录入 = 正常会话 + 捕获标志（captureArmed）：听到的第一句识别原文自动带回，页面确认后保存。
 * 引擎侧：CustomBindings 存储 → CommandMatcher 外挂别名（保存即生效）+ ASR 热词偏置自动带上。
 */
class BindingActivity : ThemedActivity() {

    private lateinit var personalList: PersonalList
    private val handler = Handler(Looper.getMainLooper())
    private var pendingAction: String? = null

    // 轮询捕获结果（录入会话把原文写进 VoiceService.lastCaptured）
    private val capturePoll = object : Runnable {
        override fun run() {
            VoiceService.lastCaptured?.let { captured ->
                VoiceService.lastCaptured = null
                confirmCaptured(captured)
                return
            }
            handler.postDelayed(this, 400)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_binding)

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_add).setOnClickListener { pickAction() }
        personalList = PersonalList(findViewById(R.id.binding_container), findViewById(R.id.list_empty)) { phrase ->
            CustomBindings.remove(this, phrase)
            render()
        }
    }

    override fun onResume() {
        super.onResume()
        render()
        // 录入会话结束回到本页：若捕获已武装则继续等结果
        if (VoiceService.captureArmed) handler.post(capturePoll)
    }

    override fun onPause() {
        handler.removeCallbacks(capturePoll)
        super.onPause()
    }

    /** 第一步：选目标动作（既有动作按展示名排序 + 末尾「选择数字」二级入口——50 个数字不摊平列表） */
    private fun pickAction() {
        val actions = CustomBindings.BINDABLE_ACTIONS
        val labels = actions.map { it.second }.toTypedArray()
        val items = labels + "选择数字（点击编号 / 网格格子）"
        AlertDialog.Builder(this)
            .setTitle("绑定到哪个动作？")
            .setItems(items) { _, which ->
                if (which < actions.size) {
                    pendingAction = actions[which].first
                    startCapture()
                } else {
                    pickNumberType()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 二级入口第一步：选择普通编号或当前网格的格子。 */
    private fun pickNumberType() {
        val types = arrayOf(
            "点击编号 N（屏幕元素编号，1~${CustomBindings.MAX_NUMBER}）",
            "点击第 N 格（须先显示对应格子）",
        )
        AlertDialog.Builder(this)
            .setTitle("选择数字类型")
            .setItems(types) { _, which ->
                val isGrid = which == 1
                val max = if (isGrid) CustomBindings.GRID_CELLS else CustomBindings.MAX_NUMBER
                showNumberGrid(isGrid, max)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 二级入口第二步：数字大按钮网格（5 列排开、可滚动，点选即进入语音录入——不打字不报数） */
    private fun showNumberGrid(isGrid: Boolean, max: Int) {
        val dp = { v: Int -> (v * resources.displayMetrics.density + 0.5f).toInt() }
        var dlg: AlertDialog? = null
        val perRow = ((resources.configuration.screenWidthDp - 56) /
            (56 * resources.configuration.fontScale.coerceAtLeast(1f))).toInt().coerceIn(2, 5)
        val scroll = ScrollView(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        var num = 1
        while (num <= max) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            repeat(perRow) {
                val value = num++
                row.addView(TextView(this).apply {
                    text = if (value <= max) value.toString() else ""
                    gravity = android.view.Gravity.CENTER
                    textSize = 15f
                    setTextColor(getColor(R.color.text_primary))
                    background = getDrawable(R.drawable.bg_input)
                    layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                        setMargins(dp(4), dp(4), dp(4), dp(4))
                    }
                    if (value <= max) setOnClickListener {
                        pendingAction = if (isGrid) "grid_tap_$value" else "tap_number_$value"
                        dlg?.dismiss()
                        startCapture()
                    }
                })
            }
            column.addView(row)
        }
        scroll.addView(column)
        dlg = AlertDialog.Builder(this)
            .setTitle(if (isGrid) "点击第 N 格：选格子（1~$max）" else "点击编号：选数字（1~$max）")
            .setView(scroll)
            .setNegativeButton("取消", null)
            .create()
        dlg.show()
    }

    /** 第二步：语音录入——武装捕获标志并启动正常会话（安全链全在），说完第一句自动结束 */
    private fun startCapture() {
        VoiceService.lastCaptured = null
        VoiceService.captureArmed = true
        try {
            val i = Intent(this, VoiceService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                startForegroundService(i)
            } else {
                startService(i)
            }
            Toast.makeText(this, "请说出你的专属说法，说完将自动结束会话", Toast.LENGTH_LONG).show()
            handler.post(capturePoll)
        } catch (e: Exception) {
            VoiceService.captureArmed = false
            Toast.makeText(this, "录入启动失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** 第三步：确认绑定（原文回显，防听岔；可重录） */
    private fun confirmCaptured(captured: String) {
        val action = pendingAction
        pendingAction = null
        if (action == null) return
        val actionLabel = CustomBindings.displayAction(action)
        AlertDialog.Builder(this)
            .setTitle("确认绑定")
            .setMessage("识别结果：「$captured」\n\n是否将其绑定为「$actionLabel」的触发说法？\n绑定后，说出这句话即执行「$actionLabel」。")
            .setPositiveButton("保存绑定") { _, _ ->
                val err = CustomBindings.upsert(this, captured, action)
                if (err == null) {
                    Toast.makeText(this, "已绑定，立即生效", Toast.LENGTH_SHORT).show()
                    render()
                } else {
                    Toast.makeText(this, "$err，请重新录入", Toast.LENGTH_LONG).show()
                }
            }
            .setNeutralButton("重新录入") { _, _ ->
                pendingAction = action
                startCapture()
            }
            .setNegativeButton("放弃", null)
            .show()
    }

    private fun render() {
        personalList.submit(CustomBindings.all(this).map {
            PersonalList.Item(it.phrase, CustomBindings.displayAction(it.action))
        })
    }
}

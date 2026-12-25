package com.voicecontrol.app

import android.Manifest
import android.app.Dialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Spinner
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.text.Editable
import android.text.TextWatcher
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.voicecontrol.app.LabSettings.Service

internal class LabActivity : ThemedActivity() {
    private enum class Action { ENABLE, REPLACE, REMOVE }

    private var panel: Dialog? = null
    private lateinit var cards: List<Card>
    private val refreshCards = { cards.forEach { it.refresh() } }

    // 密钥写入时可能刚好旋转屏幕，完成后只更新正在显示的页面。
    private companion object {
        val visible = mutableSetOf<() -> Unit>()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_lab)
        TestAudio.attach(this)
        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<ScrollView>(R.id.lab_scroll).bindHeaderEdge(findViewById(R.id.scroll_edge))
        cards = listOf(Card(findViewById(R.id.lab_speech), Service.SPEECH),
            Card(findViewById(R.id.lab_ai), Service.AI))
        cards.forEach { it.showGuide(savedInstanceState?.getBoolean(it.service.id) == true) }
    }

    override fun onResume() {
        super.onResume()
        visible.add(refreshCards)
        LabAssistantSession.observe(refreshCards)
        refreshCards()
    }

    override fun onPause() {
        LabAssistantSession.remove(refreshCards)
        visible.remove(refreshCards)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        cards.forEach { outState.putBoolean(it.service.id, it.guide.visibility == View.VISIBLE) }
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        panel?.dismiss()
        super.onStop()
    }

    private fun enterAssistant() {
        // 保存密钥可能跨过切页或锁屏。离开实验室后不再自动开启聆听。
        if (refreshCards !in visible || isFinishing || isDestroyed || !LabSettings.aiEnabled(this)) return
        val reason = when {
            !VoiceControlService.isReady() -> R.string.lab_assistant_accessibility
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                R.string.lab_assistant_audio
            !LabAssistantSession.enter(this) -> R.string.lab_assistant_unavailable
            else -> return
        }
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
    }

    private inner class Card(val view: View, val service: Service) {
        val guide: View = view.findViewById(R.id.lab_guide)
        private val help = view.findViewById<TextView>(R.id.lab_help)
        private val assistant = view.findViewById<TextView>(R.id.lab_assistant)
        private val speech = service == Service.SPEECH
        private val name = getString(if (speech) R.string.lab_speech else R.string.lab_ai)
        private val toggle = view.findViewById<Switch>(R.id.lab_toggle)
        private val withScreen = !speech && LabSettings.supportsScreen
        private var updating = false

        init {
            view.findViewById<TextView>(R.id.lab_feature).text = name
            view.findViewById<TextView>(R.id.lab_provider).setText(
                if (speech) R.string.lab_speech_provider else R.string.lab_ai_provider)
            view.findViewById<TextView>(R.id.lab_first_step).setText(
                if (speech) R.string.lab_speech_first else R.string.lab_ai_first)
            view.findViewById<TextView>(R.id.lab_second_step).setText(
                if (speech) R.string.lab_speech_second else R.string.lab_ai_second)
            help.setOnClickListener {
                val open = guide.visibility != View.VISIBLE
                showGuide(open)
                guide.revealContent(open)
            }
            toggle.contentDescription = name
            view.findViewById<View>(R.id.lab_row).setOnClickListener { toggle.performClick() }
            if (!speech) view.findViewById<View>(R.id.lab_memory_button).apply {
                visibility = View.VISIBLE
                setOnClickListener { showMemory() }
            }
            if (!speech) assistant.setOnClickListener {
                if (LabAssistantSession.active) LabAssistantSession.leave() else enterAssistant()
            }
            view.findViewById<View>(R.id.lab_screen_guide).visibility = if (withScreen) View.VISIBLE else View.GONE
            toggle.setOnCheckedChangeListener { _, on ->
                if (!updating) {
                    if (on) show(Action.ENABLE) else LabSettings.setEnabled(this@LabActivity, service, false)
                    refresh()
                }
            }
            view.findViewById<View>(R.id.lab_replace).apply {
                contentDescription = getString(R.string.lab_replace_title, name)
                if (!speech) {
                    (this as TextView).setText(R.string.lab_change_model)
                    contentDescription = text
                }
                setOnClickListener { show(Action.REPLACE) }
            }
            view.findViewById<View>(R.id.lab_remove).apply {
                contentDescription = getString(R.string.lab_remove_title, name)
                setOnClickListener { show(Action.REMOVE) }
            }
        }

        fun showGuide(open: Boolean) {
            guide.visibility = if (open) View.VISIBLE else View.GONE
            help.setText(if (open) R.string.lab_collapse else R.string.lab_how)
        }

        fun refresh() {
            updating = true
            val context = this@LabActivity
            if (!speech) {
                val target = LabSettings.profile(context)
                view.findViewById<TextView>(R.id.lab_provider).text =
                    getString(R.string.lab_profile_display,target.display,target.model)
            }
            val enabled = LabSettings.enabled(context, service)
            val renew = LabSettings.needsConsent(context, service)
            val inAssistant = !speech && enabled && LabAssistantSession.active
            assistant.visibility = if (!speech && enabled) View.VISIBLE else View.GONE
            view.findViewById<View>(R.id.lab_assistant_divider).visibility = assistant.visibility
            assistant.setText(if (inAssistant) R.string.lab_assistant_leave else R.string.lab_assistant_enter)
            view.findViewById<TextView>(R.id.lab_example).setText(when {
                speech && renew -> R.string.lab_speech_reenable
                speech -> R.string.lab_speech_example
                renew -> R.string.lab_ai_reenable
                inAssistant -> R.string.lab_assistant_ready
                withScreen -> R.string.lab_ai_screen_example
                else -> R.string.lab_ai_example
            })
            toggle.isChecked = enabled
            toggle.isEnabled = !service.pending
            view.findViewById<View>(R.id.lab_manage).visibility =
                if (LabSettings.saved(context, service) && !service.pending) View.VISIBLE else View.GONE
            updating = false
        }

        private fun show(action: Action) {
            if (panel != null || service.pending) return
            val context = this@LabActivity
            val remove = action == Action.REMOVE
            val replace = action == Action.REPLACE
            val needsKey = replace || action == Action.ENABLE && !LabSettings.saved(context, service)
            val dialog = Dialog(context)
            panel = dialog
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.window?.apply {
                if (needsKey) addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            }
            dialog.setContentView(R.layout.dialog_lab)
            dialog.findViewById<TextView>(R.id.lab_dialog_title).text = when (action) {
                Action.ENABLE -> getString(R.string.lab_enable, name)
                Action.REMOVE -> getString(R.string.lab_remove_title, name)
                Action.REPLACE -> if (speech) getString(R.string.lab_replace_title,name) else getString(R.string.lab_change_model)
            }
            val info = dialog.findViewById<TextView>(R.id.lab_dialog_info)
            val initialInfo = when {
                remove -> getString(R.string.lab_key_delete_note, name)
                replace && !speech -> getString(R.string.lab_changing_profile)
                replace -> getString(R.string.lab_replace_note, name)
                speech -> getString(R.string.lab_speech_consent)
                else -> getString(R.string.lab_ai_consent,
                    getString(if (withScreen) R.string.lab_ai_screen_consent else R.string.lab_ai_text_consent))
            }
            val field = dialog.findViewById<EditText>(R.id.lab_key)
            val label = dialog.findViewById<TextView>(R.id.lab_key_label)
            val hint = dialog.findViewById<TextView>(R.id.lab_key_hint)
            val saved = LabSettings.profile(context)
            val picker = dialog.findViewById<Spinner>(R.id.lab_vendor)
            val model = dialog.findViewById<EditText>(R.id.lab_model)
            val endpoint = dialog.findViewById<EditText>(R.id.lab_endpoint)
            val vendors = LabProfile.Provider.values()
            info.text = initialInfo
            if (!speech && !remove) {
                info.text = initialInfo.replace("DeepSeek",saved.display)
                if (needsKey) {
                    dialog.findViewById<View>(R.id.lab_target).visibility = View.VISIBLE
                    fun select(vendor: LabProfile.Provider) {
                        val custom = vendor == LabProfile.Provider.CUSTOM
                        field.text.clear()
                        model.setText(if (vendor == saved.provider) saved.model else vendor.defaultModel)
                        dialog.findViewById<View>(R.id.lab_custom).visibility = if (custom) View.VISIBLE else View.GONE
                        endpoint.setText(if (custom && saved.provider == vendor) saved.url else "")
                        info.text = initialInfo.replace("DeepSeek",if (custom) "所填地址对应的服务" else vendor.label)
                    }
                    picker.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                        vendors.map { it.label })
                    picker.setSelection(saved.provider.ordinal)
                    var current = saved.provider
                    select(current)
                    picker.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                        override fun onNothingSelected(parent: AdapterView<*>) = Unit
                        override fun onItemSelected(parent: AdapterView<*>, item: View?, i: Int, id: Long) {
                            if (current == vendors[i]) return
                            current = vendors[i]
                            select(current)
                        }
                    }
                    endpoint.addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(s: Editable?) { field.text.clear() }
                    })
                }
            }
            if (needsKey) {
                label.setText(if (speech) R.string.lab_speech_key else R.string.lab_ai_key)
                field.protectSecret()
                hint.text = listOfNotNull(
                    if (speech) getString(R.string.lab_speech_hint) else null,
                    getString(R.string.lab_key_privacy)
                ).joinToString("")
            } else {
                field.visibility = View.GONE
                label.visibility = View.GONE
                if (remove) hint.visibility = View.GONE else hint.setText(R.string.lab_permission_hint)
            }
            dialog.setOnDismissListener {
                field.text.clear()
                panel = null
            }
            dialog.findViewById<View>(R.id.lab_cancel).setOnClickListener { dialog.dismiss() }
            val agree = dialog.findViewById<TextView>(R.id.lab_agree)
            agree.setText(when (action) {
                Action.REMOVE -> R.string.lab_remove
                Action.REPLACE -> R.string.lab_save
                else -> R.string.lab_agree
            })
            if (remove) {
                agree.setBackgroundResource(R.drawable.btn_round_gray)
                agree.setTextColor(getColor(R.color.shortcut_discard_text))
            }
            agree.setOnClickListener {
                val target = if (!speech && needsKey)
                    LabProfile.make(vendors[picker.selectedItemPosition],model.text.toString(),endpoint.text.toString())
                    else saved
                if (target == null) {
                    hint.setText(R.string.lab_invalid_profile)
                    hint.setTextColor(getColor(R.color.shortcut_discard_text))
                    return@setOnClickListener
                }
                val key = if (needsKey) field.text.toString().trim() else null
                if (key != null && (field.length() > 512 || !LabKey.valid(key))) {
                    hint.setText(R.string.lab_key_invalid)
                    hint.setTextColor(getColor(R.color.shortcut_discard_text))
                    return@setOnClickListener
                }
                agree.isEnabled = false
                dialog.dismiss()
                if (needsKey || remove) {
                    val enable = !remove && (!replace || LabSettings.enabled(context, service))
                    LabSettings.change(context, service, key, enable,target) { ok ->
                        visible.forEach { it() }
                        if (ok && !speech && action == Action.ENABLE) {
                            enterAssistant()
                            return@change
                        }
                        val message = when {
                            !ok -> getString(if (remove) R.string.lab_key_delete_failure else R.string.lab_key_failure)
                            remove -> getString(R.string.lab_removed)
                            replace -> getString(R.string.lab_updated)
                            else -> getString(R.string.lab_service_ready, name)
                        }
                        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
                    }
                } else {
                    LabSettings.setEnabled(context, service, true)
                    if (!speech) enterAssistant()
                }
                refresh()
            }
            dialog.showPanel()
            val metrics = resources.displayMetrics
            dialog.window?.setLayout(minOf((metrics.widthPixels * .92).toInt(),
                (metrics.density * 440).toInt()), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun showMemory() {
        if (panel != null) return
        val dialog = Dialog(this)
        panel = dialog
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        dialog.setContentView(R.layout.dialog_lab_memory)
        val list = dialog.findViewById<ViewGroup>(R.id.lab_memories)
        val memory = LabMemory(this)
        val appNames = mutableMapOf<String,String>()
        fun render() {
            list.removeAllViews()
            val items = memory.items()
            val steps = memory.menus.entries()
            fun addMemory(description: String, forget: (() -> Unit)? = null) {
                val row = layoutInflater.inflate(R.layout.row_lab_memory,list,false)
                row.findViewById<TextView>(R.id.lab_memory_text).text = description
                val remove = row.findViewById<TextView>(R.id.lab_forget)
                if (forget == null) remove.visibility = View.GONE
                else {
                    remove.contentDescription = getString(R.string.lab_forget) + description
                    remove.setOnClickListener {
                        if (remove.isSelected) {
                            forget()
                            render()
                        } else {
                            remove.isSelected = true
                            remove.setText(R.string.lab_forget_check)
                            remove.contentDescription = remove.text.toString() + description
                        }
                    }
                }
                list.addView(row)
            }
            if (items.isEmpty() && steps.isEmpty()) addMemory(getString(R.string.lab_memory_empty))
            for (item in items) addMemory(item.description) { memory.delete(item.phrase) }
            for (step in steps.asReversed()) {
                val app = appNames.getOrPut(step.app) {
                    runCatching { packageManager.getApplicationInfo(step.app,0).loadLabel(packageManager).toString() }
                        .getOrDefault(step.app)
                }
                addMemory(getString(R.string.lab_menu_step,app,step.goal,step.page,step.via)) {
                    memory.menus.forget(step)
                }
            }
        }
        render()
        val usage = dialog.findViewById<TextView>(R.id.lab_usage_value)
        usage.text = LabUsage.summary(this)
        val reset = dialog.findViewById<TextView>(R.id.lab_usage_reset)
        reset.setOnClickListener {
            if (reset.isSelected) {
                LabUsage.reset(this)
                usage.text = LabUsage.summary(this)
            }
            reset.isSelected = !reset.isSelected
            reset.setText(if (reset.isSelected) R.string.lab_reset_check else R.string.lab_reset)
        }
        dialog.findViewById<View>(R.id.lab_memory_done).setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener { panel = null }
        dialog.showPanel()
        val metrics = resources.displayMetrics
        dialog.window?.setLayout(minOf((metrics.widthPixels * .92).toInt(),
            (metrics.density * 440).toInt()), ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun EditText.protectSecret() {
        isSaveFromParentEnabled = false
        if (Build.VERSION.SDK_INT >= 26) {
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        if (Build.VERSION.SDK_INT >= 30)
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
    }
}

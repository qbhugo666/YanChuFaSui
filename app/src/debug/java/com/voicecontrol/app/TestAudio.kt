package com.voicecontrol.app

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.io.File
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 只存在于 debug。跟随聆听，不额外开麦。音频线程不等待文件、无障碍节点或密钥。 */
internal class TestAudio(context: Context, private val level: Int) {
    companion object {
        private const val PREFS = "test_audio"
        private const val ON = "enabled"
        private const val WARNING = "last_issue"
        private const val WHEN = "last_issue_time"
        private const val BYTES = 3200 * 4
        private val main = Handler(Looper.getMainLooper())
        private val io = ThreadPoolExecutor(1,1,10,TimeUnit.SECONDS,LinkedBlockingQueue(),java.util.concurrent.ThreadFactory {
            Thread(it,"VoiceSamples").apply { priority = Thread.MIN_PRIORITY }
        }).apply { allowCoreThreadTimeOut(true) }
        private lateinit var choice: TestAudioChoice
        private val armed get() = choice.token != null
        private lateinit var sink: TestAudioSink
        private var indicator: WeakReference<View>? = null
        fun attachIndicator(row: LinearLayout) {
            init(row.context)
            val size = (7 * row.resources.displayMetrics.density + .5f).toInt()
            val dot = View(row.context).apply {
                contentDescription = resources.getString(R.string.test_audio_enabled)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFFFFCC80.toInt())
                }
                visibility = if (armed) View.VISIBLE else View.GONE
            }
            indicator = WeakReference(dot)
            row.addView(dot,size,size)
        }
        private fun directory(app: Context) = File(app.noBackupFilesDir,"voice_samples")
        @Synchronized private fun init(context: Context) {
            if (::choice.isInitialized) return
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
            choice = TestAudioChoice(prefs.getBoolean(ON,false)) { on ->
                prefs.edit().putBoolean(ON,on).apply()
            }
            sink = TestAudioSink(io,{ WavJournal(directory(app)) },SystemClock::elapsedRealtime) { issue ->
                // 仅保存原因和时间。系统可以拦截 Toast，用户仍能在实验室查看。
                Log.w("VoiceSamples","sample gap: "+issue.name)
                prefs.edit().putString(WARNING,issue.name).putLong(WHEN,System.currentTimeMillis()).apply()
            }
        }
        private fun setByUser(on: Boolean) {
            choice.change(on)
            main.post { indicator?.get()?.visibility = if (armed) View.VISIBLE else View.GONE }
            sink.reset()
        }

        private fun usageText(app: Context, bytes: Long): String {
            val amount = when {
                bytes == 0L -> "0 MB"
                bytes < 1_000_000 -> app.getString(R.string.test_audio_kb, (bytes + 999) / 1000)
                bytes < 1_000_000_000 -> app.getString(R.string.test_audio_mb, bytes / 1e6)
                else -> app.getString(R.string.test_audio_gb, bytes / 1e9)
            }
            val label = app.getString(R.string.test_audio_bytes,amount)
            val prefs = app.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
            val message = when (prefs.getString(WARNING,null)) {
                TestAudioSink.Issue.BUSY.name -> R.string.test_audio_busy
                TestAudioSink.Issue.SPACE.name -> R.string.test_audio_space
                TestAudioSink.Issue.SAVE_FAILED.name -> R.string.test_audio_failed
                else -> return label
            }
            val time = android.text.format.DateFormat.format("MM-dd HH:mm", prefs.getLong(WHEN,0L))
            return label + "\n" + app.getString(R.string.test_audio_last_issue,time,app.getString(message))
        }
        fun notification(context: Context, text: String): String {
            init(context)
            return if (armed) "测试录音已开 · $text" else text
        }
        fun attach(activity: Activity) {
            val app = activity.applicationContext
            init(app)
            val list = activity.findViewById<ScrollView>(R.id.lab_scroll).getChildAt(0) as LinearLayout
            val view = activity.layoutInflater.inflate(R.layout.test_audio_card,list,false)
            list.addView(view,list.childCount-1)
            val toggle = view.findViewById<Switch>(R.id.test_audio_toggle)
            val usage = view.findViewById<TextView>(R.id.test_audio_usage)
            toggle.isChecked = armed
            view.findViewById<View>(R.id.test_audio_row).setOnClickListener { toggle.performClick() }
            toggle.setOnCheckedChangeListener { _, enabled -> if (enabled != armed) setByUser(enabled) }
            val refresh = object : Runnable {
                override fun run() {
                    if (!view.isAttachedToWindow) return
                    toggle.isChecked = armed
                    io.execute {
                        val bytes = directory(app).listFiles()?.sumOf { it.length() } ?: 0L
                        main.post {
                            if (!view.isAttachedToWindow) return@post
                            usage.text = usageText(app,bytes)
                            view.postDelayed(this,10000)
                        }
                    }
                }
            }
            view.post(refresh)
        }
    }

    private val writerId = Any()
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)
    private val lock = app.getSystemService(KeyguardManager::class.java)
    private var block = ByteBuffer.allocate(BYTES).order(ByteOrder.LITTLE_ENDIAN)
    private var start = 0L
    private var epoch = -1L
    private var version: Any? = null
    private var started = false
    init { init(app) }

    fun frame(raw: ShortArray, filtered: FloatArray, daily: Boolean) {
        val current = choice.token
        if (current == null && !started) return
        val focus = VoiceControlService.labService()?.labFocusEpoch
        if (current == null || !daily || focus == null) {
            if (started) close()
            return
        }
        if (block.position() != 0 && (focus != epoch || version !== current)) close()
        if (block.position() == 0) {
            started = true
            version = current
            start = System.currentTimeMillis() - filtered.size/16
            epoch = focus
        }
        if (block.remaining() < filtered.size * 4) {
            flush()
            start = System.currentTimeMillis() - filtered.size/16
        }
        WavJournal.stereo(raw,filtered,filtered.size,block)
        if (!block.hasRemaining()) flush()
    }

    private fun flush() {
        if (block.position() == 0) return
        val payload = block
        block = ByteBuffer.allocate(BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val whenMs = start
        val expected = epoch
        val token = version
        sink.submit(writerId,payload,whenMs,level) {
            if (token == null || token !== choice.token) return@submit null
            val service = VoiceControlService.labService() ?: return@submit null
            if (expected != service.labFocusEpoch || power?.isInteractive != true ||
                lock?.isKeyguardLocked != false || audio?.mode != AudioManager.MODE_NORMAL ||
                !service.labSpeechAllowed() || expected != service.labFocusEpoch ||
                token !== choice.token) return@submit null
            audio.isMusicActive
        }
    }

    fun close() {
        if (!started) return
        if (version != null && version === choice.token && epoch == VoiceControlService.labService()?.labFocusEpoch) flush()
        block.array().fill(0)
        block.clear()
        version = null
        started = false
        sink.finish(writerId)
    }
}

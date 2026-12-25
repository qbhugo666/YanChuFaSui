package com.voicecontrol.app

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 只在本机保存密文。录音循环只读开关，密钥操作由工作线程完成。 */
internal object LabSettings {
    enum class Service(val id: String) {
        SPEECH("speech"), AI("ai");

        val alias get() = "voicecontrol.lab.$id.v1"
        fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, alias))
        // 同意范围跟密钥分开。旧版未同意对话，系统升级后也不能把文字授权扩大为看屏。
        fun consentKey(supportsScreen: Boolean) = when {
            this == SPEECH -> "speech_auto_v1"
            supportsScreen -> "ai_chat_screen_v3"
            else -> "ai_chat_text_v3"
        }

        inline fun approved(supportsScreen: Boolean, checked: (String) -> Boolean) =
            checked(id) && checked(consentKey(supportsScreen))
        @Volatile internal var present: Boolean? = null
        internal var pending = false
    }

    private const val KEYSTORE = "AndroidKeyStore"
    @Volatile var speechRevision = 0L
        private set
    val supportsScreen get() = Build.VERSION.SDK_INT >= 34
    private fun prefs(context: Context) = context.getSharedPreferences("lab_switches", Context.MODE_PRIVATE)

    // 系统恢复旧开关时，另一台设备没有本机的密钥文件，不能自行开启。
    fun saved(context: Context, service: Service): Boolean =
        service.present ?: service.file(context).baseFile.isFile.also { service.present = it }

    fun enabled(context: Context, service: Service): Boolean {
        val state = prefs(context)
        return service.approved(supportsScreen) { state.getBoolean(it, false) } && saved(context, service)
    }

    fun speechEnabled(context: Context) = enabled(context, Service.SPEECH)
    fun aiEnabled(context: Context) = enabled(context, Service.AI)
    fun screenEnabled(context: Context) = supportsScreen && aiEnabled(context)
    fun needsConsent(context: Context, service: Service): Boolean {
        val state = prefs(context)
        return state.getBoolean(service.id, false) && !enabled(context, service) && saved(context, service)
    }

    fun speechKey(context: Context) = read(context, Service.SPEECH)
    private const val PROFILE = "ai_profile_v1"
    fun profile(context: Context) = LabProfile.parse(prefs(context).getString(PROFILE,null)) ?: LabProfile.default
    fun aiKey(context: Context, expected: LabProfile): String? {
        if (expected != LabProfile.parse(prefs(context).getString(PROFILE,null))) return null
        return read(context,Service.AI,expected.binding(Service.AI.alias))
    }

    // 开关从主线程变更。关闭、更换和删除时先撤销本次任务，不等磁盘或系统密钥服务。
    fun setEnabled(context: Context, service: Service, on: Boolean) {
        val edit = prefs(context).edit()
        val enabled = on && !service.pending && saved(context, service)
        edit.putBoolean(service.id, enabled)
        val consent = service.consentKey(supportsScreen)
        if (service == Service.AI) {
            edit.remove("vision").remove("screen_task_v2").remove(service.consentKey(!supportsScreen))
        }
        if (enabled) edit.putBoolean(consent, true) else edit.remove(consent)
        edit.apply()
        if (service == Service.SPEECH) speechRevision++ else {
            LabAssistantSession.clearRequest()
            LabRuntime.settingsChanged()
        }
    }

    /** 仅在用户点「同意并开启」后写入。null 表示用户确认移除。写入失败保持关闭。 */
    fun change(context: Context, service: Service, key: String?, enable: Boolean,
               target: LabProfile = LabProfile.default, done: (Boolean) -> Unit) {
        if (service.pending || key != null && !LabKey.valid(key)) {
            done(false)
            return
        }
        val app = context.applicationContext
        service.pending = true
        setEnabled(app, service, false)
        Thread({
            val success = runCatching {
                val file = service.file(app)
                if (key == null) {
                    file.delete()
                    check(!file.baseFile.exists())
                    keystore().deleteEntry(service.alias)
                } else {
                    val secret = keystore().getKey(service.alias, null) as? SecretKey ?: generate(service.alias)
                    val binding = if (service == Service.AI) target.binding(service.alias) else service.alias
                    val encrypted = LabKey.seal(secret, binding, key)
                    val output = file.startWrite()
                    try {
                        output.write(encrypted)
                        file.finishWrite(output)
                    } catch (failure: Exception) {
                        file.failWrite(output)
                        throw failure
                    }
                    check(file.readFully().contentEquals(encrypted))
                }
                if (service == Service.AI) check(prefs(app).edit()
                    .putString(PROFILE,if (key == null) null else target.identity).commit())
            }.isSuccess
            Handler(Looper.getMainLooper()).post {
                service.present = null
                service.pending = false
                setEnabled(app, service, success && key != null && enable)
                done(success)
            }
        }, "LabKeyStore").start()
    }

    private fun read(context: Context, service: Service, binding: String = service.alias): String? {
        if (!enabled(context, service)) return null
        return runCatching {
            val secret = keystore().getKey(service.alias, null) as? SecretKey ?: return null
            // 读取已经提交的文件，不让正在退出的旧任务恢复 AtomicFile 的临时副本。
            val file = service.file(context).baseFile
            if (file.length() !in 1L..LabKey.MAX_BYTES.toLong()) return null
            LabKey.open(secret, binding, file.readBytes())?.takeIf { enabled(context, service) }
        }.getOrNull()
    }

    private fun keystore() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun generate(alias: String): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
            generateKey()
        }
}

internal object LabKey {
    private const val IV = 12
    private const val TAG = 16
    const val MAX_BYTES = IV + 512 + TAG

    fun valid(value: String) = value.length in 8..512 && value.all { it in '!'..'~' }

    fun seal(key: SecretKey, alias: String, value: String): ByteArray {
        require(valid(value))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == IV)
        cipher.updateAAD(alias.toByteArray())
        val bytes = value.toByteArray()
        return try { cipher.iv + cipher.doFinal(bytes) } finally { bytes.fill(0) }
    }

    fun open(key: SecretKey, alias: String, data: ByteArray): String? = runCatching {
        if (data.size !in (IV + TAG + 8)..MAX_BYTES) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG * 8, data, 0, IV))
        cipher.updateAAD(alias.toByteArray())
        val bytes = cipher.doFinal(data, IV, data.size - IV)
        try { String(bytes, Charsets.UTF_8).takeIf(::valid) } finally { bytes.fill(0) }
    }.getOrNull()
}

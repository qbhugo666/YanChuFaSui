package com.voicecontrol.app

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** 单写线程。左右声道只交错一次，保留麦克风原始整数和同一采样点的主识别输入。 */
internal class WavJournal(
    private val root: File,
    private val limit: Long = 20_000_000_000L,
    private val free: () -> Long = { android.os.StatFs(root.absolutePath).availableBytes - 1_073_741_824L },
    private val blockSize: Int = 60 * 16000 * 4
) : Closeable {
    companion object {
        private const val HEADER = 44
        internal fun stereo(left: ShortArray, right: FloatArray, count: Int, dest: ByteBuffer) {
            for (i in 0 until count) {
                dest.putShort(left[i])
                dest.putShort((right[i] * 32768f).roundToInt().coerceIn(-32768,32767).toShort())
            }
        }
        private fun header(size: Int) = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(size+36); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(2); putInt(16000); putInt(64000)
            putShort(4); putShort(16); put("data".toByteArray()); putInt(size)
        }.array()

        private fun seal(file: File, out: RandomAccessFile) {
            out.use {
                val valid = (it.length()-HEADER).coerceAtLeast(0) / 4 * 4
                if (valid == 0L) { it.close(); file.delete(); return }
                it.setLength(valid + HEADER)
                it.seek(0); it.write(header(valid.toInt()))
            }
            val done = File(file.parentFile, file.nameWithoutExtension + ".wav")
            check(!done.exists() && file.renameTo(done))
        }
    }

    private var file: File? = null
    private var stream: RandomAccessFile? = null
    private var size = 0
    private var tag = ""
    private var total = 0L
    private var available = 0L

    init {
        check(root.isDirectory || root.mkdirs())
        for (f in checkNotNull(root.listFiles())) {
            if (f.isFile && f.extension == "part" && f.name.startsWith("voice_") && f.length() <= HEADER + blockSize)
                seal(f,RandomAccessFile(f,"rw"))
        }
        total = checkNotNull(root.listFiles()).sumOf { it.length() }
    }

    /** 仅导出已封口的 wav。触及容量或剩余空间下限时立即结束，不轮删。 */
    fun append(data: ByteArray, n: Int, startMs: Long, level: Int, media: Boolean): Boolean {
        require(n in 4..data.size && n % 4 == 0)
        val suffix = "_L${level}_" + if (media) "media" else "daily"
        if (tag != suffix || size + n > blockSize) close()
        if (stream == null || available < n) available = free()
        val need = n + if (stream == null) HEADER else 0
        if (total + need > limit || available < need) { close(); return false }
        if (stream == null) {
            var time = startMs
            var path: File
            do {
                path = File(root,"voice_${time++}$suffix.part")
            } while (File(root,path.nameWithoutExtension+".wav").exists() || !path.createNewFile())
            file = path
            tag = suffix
            stream = RandomAccessFile(path,"rw").also { it.write(header(0)) }
        }
        stream!!.write(data,0,n)
        size += n
        total += need
        available -= need
        if (size == blockSize || total == limit) close()
        return total < limit
    }

    override fun close() {
        val out = stream ?: return
        stream = null
        size = 0
        seal(checkNotNull(file),out)
        file = null
    }
}

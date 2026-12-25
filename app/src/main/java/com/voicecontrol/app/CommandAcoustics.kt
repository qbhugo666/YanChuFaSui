package com.voicecontrol.app

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.*

/**
 * 只在本机有人工核对过的发音样本时使用。数据文件只能描述固定口令的声音，不能定义动作。
 * 每次比较完整语音的短时频谱和音节顺序。没有足够接近且明确胜出的样本就返回空。
 */
internal class CommandAcoustics private constructor(private val examples: List<Pair<Word, ByteArray>>) {
    enum class Word(val phrase: String, val limit: Double, val required: Int = 1) {
        RESET("重置", .125), DOUBLE("双击", .15), CLEAR("清空", .10, 3), DELETE("删除", .10, 3),
        ONCE("重复一次", .14), TWICE("重复两次", .14), THREE("重复三次", .14)
    }

    // 限定一种请求。即使另一种声音更像，也只否决，不替用户换成另一种动作。
    fun confirms(request: Word, samples: FloatArray, verifiedCount: Boolean = false): Boolean {
        val query = describe(samples) ?: return false
        var nearest = Double.POSITIVE_INFINITY
        var rival = Double.POSITIVE_INFINITY
        var votes = 0
        for ((kind, reference) in examples) {
            val distance = distance(query, reference)
            if (kind == request) {
                nearest = min(nearest, distance)
                if (distance <= request.limit) votes++
            } else rival = min(rival, distance)
        }
        // 删字需要多份参考发音一致。同一份数据不能重复投票。
        if (votes < request.required || nearest >= rival) return false
        // 读速不同的两遍均听到「一次」，且第二遍完整听回「重复一次」。
        // 还要求两份参考发音一致且目标是最相近的一类，避免和「两次」混淆。
        return nearest + .025 < rival || (verifiedCount && request == Word.ONCE && votes >= 2)
    }

    companion object {
        const val FILE_NAME = "command-acoustics.v1"
        const val MAGIC = 0x56434131
        private const val CHANNELS = 24
        private const val FFT = 512
        private const val WINDOW = 400
        private const val STEP = 240
        private const val MAX_FRAMES = 144
        private const val MAX_SIZE = 96 * 1024
        private const val SCALE = 127.0

        fun load(file: File): CommandAcoustics? = runCatching {
            if (!file.isFile || file.length() !in 40L..MAX_SIZE.toLong()) return null
            decode(file.readBytes())
        }.getOrNull()

        fun decode(bytes: ByteArray): CommandAcoustics? = runCatching {
            require(bytes.size in 40..MAX_SIZE)
            val end = bytes.size - 32
            val hash = MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, end) }.digest()
            require(hash.contentEquals(bytes.copyOfRange(end, bytes.size)))
            val input = DataInputStream(ByteArrayInputStream(bytes, 0, end))
            require(input.readInt() == MAGIC)
            val items = mutableListOf<Pair<Word, ByteArray>>()
            repeat(input.readUnsignedByte().also { require(it in 1..32) }) {
                val word = Word.valueOf(input.readUTF())
                val frames = input.readUnsignedByte().also { require(it in 5..MAX_FRAMES) }
                val vector = ByteArray(frames * CHANNELS).also { input.readFully(it) }
                require(items.none { (_, other) -> other.contentEquals(vector) })
                items.add(word to vector)
            }
            require(input.available() == 0)
            CommandAcoustics(items)
        }.getOrNull()

        private val hann = DoubleArray(WINDOW) { .5 - .5 * cos(2 * PI * it / (WINDOW - 1)) }
        private val cosine = DoubleArray(FFT / 2) { cos(-2 * PI * it / FFT) }
        private val sine = DoubleArray(FFT / 2) { sin(-2 * PI * it / FFT) }
        private val frequency = IntArray(CHANNELS + 1) { i ->
            ((780.0 * (8300.0 / 780).pow(i.toDouble() / CHANNELS) - 700) * FFT / 16000).roundToInt()
        }
        private val reverse = IntArray(FFT) { Integer.reverse(it) ushr (32 - Integer.numberOfTrailingZeros(FFT)) }

        // 16 kHz 单声道，每 15 ms 一帧。首尾去静音，帧内归一化，音量大小不作为口令依据。
        fun describe(pcm: FloatArray): ByteArray? {
            if (pcm.size !in 2400..(MAX_FRAMES * STEP) || pcm.any { !it.isFinite() }) return null
            val n = (pcm.size - WINDOW) / STEP + 1
            val spectrum = DoubleArray(n * CHANNELS)
            val rms = DoubleArray(n)
            val power = DoubleArray(n)
            val real = DoubleArray(FFT)
            val imag = DoubleArray(FFT)
            for (i in 0 until n) {
                real.fill(0.0)
                imag.fill(0.0)
                for (j in 0 until WINDOW) {
                    val k = i * STEP + j
                    val v = pcm[k].toDouble()
                    rms[i] += v * v
                    real[reverse[j]] = (v - if (k == 0) 0.0 else .96 * pcm[k - 1]) * hann[j]
                }
                rms[i] = sqrt(rms[i] / WINDOW)
                transform(real, imag)
                for (band in 0 until CHANNELS) {
                    val first = frequency[band]
                    val end = frequency[band + 1]
                    var sum = 0.0
                    for (k in first until end) sum += real[k] * real[k] + imag[k] * imag[k]
                    val energy = sum / (end - first)
                    spectrum[i * CHANNELS + band] = energy
                    power[i] += energy
                }
            }
            val peak = rms.max()
            if (peak < .001) return null
            val maxPower = power.max()
            fun voiced(i: Int) = rms[i] > peak * .07 || power[i] > maxPower * .045
            if (rms.indices.count(::voiced) < 5) return null
            val first = max(0, rms.indices.first(::voiced) - 1)
            val end = min(n, rms.indices.last(::voiced) + 2)
            val floor = spectrum.max() * .0002 + 1e-10
            val out = ByteArray((end - first) * CHANNELS)
            for (i in first until end) {
                val from = i * CHANNELS
                var mean = 0.0
                for (k in from until from + CHANNELS) {
                    spectrum[k] = ln(spectrum[k] + floor)
                    mean += spectrum[k]
                }
                var norm = 0.0
                for (k in from until from + CHANNELS) {
                    spectrum[k] -= mean / CHANNELS
                    norm += spectrum[k] * spectrum[k]
                }
                val factor = SCALE / max(3.0, sqrt(norm))
                for (k in from until from + CHANNELS)
                    out[k - first * CHANNELS] = (spectrum[k] * factor).roundToInt().toByte()
            }
            return out
        }

        private fun transform(re: DoubleArray, im: DoubleArray) {
            var half = 1
            while (half < FFT) {
                val stride = FFT / (2 * half)
                for (base in 0 until FFT step 2 * half) for (i in 0 until half) {
                    val a = base + i
                    val b = a + half
                    val c = cosine[i * stride]
                    val s = sine[i * stride]
                    val x = re[b] * c - im[b] * s
                    val y = re[b] * s + im[b] * c
                    re[b] = re[a] - x
                    im[b] = im[a] - y
                    re[a] += x
                    im[a] += y
                }
                half *= 2
            }
        }

        // 限带动态时间规整。允许一部分音节说得快些，但不能跳过开头、结尾或任一整帧。
        private fun distance(a: ByteArray, b: ByteArray): Double {
            val n = a.size / CHANNELS
            val m = b.size / CHANNELS
            if (min(n, m) < .53 * max(n, m)) return Double.POSITIVE_INFINITY
            var previous = DoubleArray(m + 1) { Double.POSITIVE_INFINITY }
            var current = DoubleArray(m + 1)
            previous[0] = 0.0
            for (i in 1..n) {
                current.fill(Double.POSITIVE_INFINITY)
                val center = i.toDouble() / n
                for (j in max(1, ((center - .24) * m).toInt())..min(m, ((center + .24) * m).toInt() + 1)) {
                    var dot = 0
                    for (k in 0 until CHANNELS)
                        dot += a[(i - 1) * CHANNELS + k] * b[(j - 1) * CHANNELS + k]
                    val cost = .5 * (1 - dot / (SCALE * SCALE))
                    current[j] = cost + min(previous[j - 1] + cost, min(previous[j], current[j - 1]) + .04)
                }
                val tmp = previous
                previous = current
                current = tmp
            }
            return previous[m] / (n + m)
        }
    }
}

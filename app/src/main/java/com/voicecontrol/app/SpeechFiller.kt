package com.voicecontrol.app

/** 只核对整句语气词。不能单靠字数、响度或持续时间，把用户轻声说的「嗯」删掉。 */
internal object SpeechFiller {
    private const val FRAME = 320 // 16 kHz，20 ms
    private const val MIN_CORRELATION = .67f
    private const val FILLERS = "嗯呃啊噢哦唉哎呀诶欸嘿哈喂"
    private const val MARKS = "，。！？、…,.!?~～ "

    fun onlyFillers(text: String): Boolean = text.any { it in FILLERS } &&
        text.all { it in FILLERS || it in MARKS }

    fun reject(text: String, samples: FloatArray): Boolean =
        onlyFillers(text) && !voicedReply(samples)

    fun voicedReply(samples: FloatArray): Boolean {
        val frames = samples.size / FRAME
        if (frames < 4) return false
        val power = FloatArray(frames)
        for (i in power.indices) {
            var sum = 0f
            for (j in i * FRAME until (i + 1) * FRAME) sum += samples[j] * samples[j]
            if (!sum.isFinite()) return false
            power[i] = sum / FRAME
        }
        // 相对本句较安静的部分找起伏。持续的风扇声即使很响，也没有一次明确的开口。
        val sorted = power.sortedArray()
        val peak = sorted.last()
        val floor = sorted[frames / 5]
        if (peak <= floor * 4 || peak < 1e-8f) return false
        val threshold = maxOf(peak / 25, floor * 2)
        // 「喂」「唉」的元音会很快变化。连续 60 ms 有声音，其中 40 ms 有音高即可。
        var active = 0
        var voiced = 0
        for (i in 1 until frames) {
            if (power[i] <= threshold) {
                active = 0
                voiced = 0
                continue
            }
            active++
            voiced = ((voiced shl 1) and 7) or if (periodic(samples, i * FRAME)) 1 else 0
            if (active >= 3 && voiced.countOneBits() >= 2) return true
        }
        return false
    }

    // 鼻音和有声元音会连续几个周期形状相近。只算可疑短句，不在常驻录音循环逐帧运行。
    private fun periodic(samples: FloatArray, start: Int): Boolean {
        for (lag in 40..224 step 2) {
            var xy = 0f
            var xx = 0f
            var yy = 0f
            for (j in start until start + FRAME step 2) {
                val x = samples[j]
                val y = samples[j - lag]
                xy += x * y
                xx += x * x
                yy += y * y
            }
            if (xy > 0 && xy * xy >= MIN_CORRELATION * MIN_CORRELATION * xx * yy) return true
        }
        return false
    }
}

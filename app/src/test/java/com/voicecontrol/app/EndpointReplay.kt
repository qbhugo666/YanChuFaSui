package com.voicecontrol.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer

/**
 * 电脑端验证句尾。检测器和识别模型由 Python 本地调用，真实候选与最终片段交给
 * 生产缓存判断。只交换音频、时间和是否命中，不输出原声、转写或执行任何操作。
 */
internal object EndpointReplay {
    /** 批量跑真实的断句输入逻辑，电脑回放不能自己实现另一套门槛。 */
    fun prepare(input: DataInputStream, output: DataOutputStream, level: Int, playing: Boolean) {
        val size = input.readInt()
        require(size in 0..(120 * 16000) && size % SoftSpeech.SLICE == 0)
        val data = ByteArray(size * 4)
        input.readFully(data)
        val words = ByteBuffer.wrap(data).asFloatBuffer()
        val signal = EndpointInput(level) { playing }
        val frame = FloatArray(SoftSpeech.SLICE)
        while (words.hasRemaining()) {
            val pos = words.position()
            words.get(frame)
            val vad = signal.detectorFrame(frame, local = true)
            if (vad !== frame) {
                words.position(pos)
                words.put(vad)
                // Python 保留整份原始样本并按原生切点复核，这里可逐帧释放。
                check(signal.take(pos, vad.copyOf()).contentEquals(frame))
            }
        }
        output.write(data)
        output.flush()
    }

    @JvmStatic fun main(args: Array<String>) {
        val input = DataInputStream(System.`in`.buffered())
        val output = DataOutputStream(System.out.buffered())
        val detector = object : EndpointPreview.Detector {
            var next: EndpointPreview.Segment? = null
            override fun accept(frame: FloatArray) = next.also { next = null }
            override fun reset() { next = null }
            override fun close() {}
        }
        val frame = FloatArray(SoftSpeech.SLICE)
        var media = false
        val level = args.first().toInt()
        with(RecognitionSensitivity) {
            for (f in listOf(minSilence(level), vadThreshold(level), minSpeech(level), maxSpeech(level),
                EndpointPreview.GAP)) output.writeFloat(f)
        }
        output.writeInt(frame.size)
        output.flush()
        fun read() = EndpointPreview.Segment(input.readInt(), FloatArray(input.readInt()) { input.readFloat() })
        EndpointPreview(detector, { "ready" }, { !media }).use { preview ->
            while (true) {
                when (val op = input.read()) {
                    -1 -> return
                    7 -> prepare(input, output, level, media)
                    0 -> { preview.reset(); media = input.readBoolean() }
                    1 -> {
                        val flags = input.readUnsignedByte()
                        detector.next = read()
                        val before = preview.started
                        preview.offer(frame, EndpointPreview.enabled(level), flags and 1 != 0) { flags and 2 != 0 }
                        output.writeBoolean(preview.started != before)
                        output.flush()
                    }
                    2 -> {
                        val main = read()
                        output.writeBoolean(preview.finish(main.start, main.samples) != null)
                        output.flush()
                    }
                    else -> error("Bad event $op")
                }
            }
        }
    }
}

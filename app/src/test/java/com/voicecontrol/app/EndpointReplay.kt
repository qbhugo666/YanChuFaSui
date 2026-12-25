package com.voicecontrol.app

import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * 电脑端验证句尾。检测器和识别模型由 Python 本地调用，真实候选与最终片段交给
 * 生产缓存判断。只交换音频、时间和是否命中，不输出原声、转写或执行任何操作。
 */
internal object EndpointReplay {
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

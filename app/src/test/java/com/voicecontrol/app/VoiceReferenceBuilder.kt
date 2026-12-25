package com.voicecontrol.app

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest

/** 从电脑上人工核实过的单句生成私有发音参考，应用和回放复用同一套特征提取。 */
internal object VoiceReferenceBuilder {
    @JvmStatic fun main(args: Array<String>) {
        val input = DataInputStream(System.`in`.buffered())
        val output = ByteArrayOutputStream()
        val body = DataOutputStream(output)
        body.writeInt(CommandAcoustics.MAGIC)
        val count = input.readUnsignedByte().also { require(it in 1..32) }
        body.writeByte(count)
        repeat(count) {
            val tag = CommandAcoustics.Word.valueOf(input.readUTF())
            val frameCount = input.readInt().also { require(it in 2400..34560) }
            val pcm = FloatArray(frameCount) { input.readFloat() }
            val feature = requireNotNull(CommandAcoustics.describe(pcm))
            body.writeUTF(tag.name)
            body.writeByte(feature.size / 24)
            body.write(feature)
        }
        require(input.read() == -1)
        val bytes = output.toByteArray()
        val profile = bytes + MessageDigest.getInstance("SHA-256").digest(bytes)
        check(CommandAcoustics.decode(profile) != null)
        System.out.write(profile)
        System.out.flush()
    }
}

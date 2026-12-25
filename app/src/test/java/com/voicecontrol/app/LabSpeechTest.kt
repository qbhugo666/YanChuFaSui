package com.voicecontrol.app

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class LabSpeechTest {
    private fun server(json: String = "{}", type: Int = 0x91, gzip: Boolean = false): ByteString {
        val payload = if (!gzip) json.toByteArray() else ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(json.toByteArray()) }
        }.toByteArray()
        return ByteBuffer.allocate(8 + payload.size + (if (type and 1 != 0) 4 else 0)).apply {
            put(0x11)
            put(type.toByte())
            put(if (gzip) 0x11 else 0x10)
            put(0)
            if (type and 1 != 0) putInt(if (type and 2 != 0) -3 else 1)
            putInt(payload.size)
            put(payload)
        }.array().toByteString()
    }

    private fun frame(data: ByteString, type: Int, seq: Int): ByteArray {
        val buffer = data.asByteBuffer()
        assertEquals(0x11, buffer.get().toInt())
        assertEquals(type, buffer.get().toInt())
        assertEquals(if (type == 0x11) 0x11 else 0x01, buffer.get().toInt())
        assertEquals(0, buffer.get().toInt())
        assertEquals(seq, buffer.int)
        assertEquals(buffer.int, buffer.remaining())
        val packed = ByteArray(buffer.remaining()).also { buffer.get(it) }
        return GZIPInputStream(packed.inputStream()).use { it.readBytes() }
    }

    private class Fake(private val timeout: Long = 2000) : WebSocket.Factory, WebSocket {
        lateinit var request: Request
        lateinit var listener: WebSocketListener
        val writes = LinkedBlockingQueue<ByteString>()
        val results = LinkedBlockingQueue<String>()
        val errors = LinkedBlockingQueue<String>()
        @Volatile var cancelled = false
        @Volatile var closed = false
        @Volatile var allowed = true
        @Volatile var writable = true
        @Volatile var failCleanup = false
        val client = LabSpeech("fake-key", { results.add(it) }, { errors.add(it) },
            { allowed }, { this }, timeout)

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            this.request = request
            this.listener = listener
            listener.onOpen(this, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(101).message("Switching Protocols").build())
            return this
        }
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String): Boolean = error("binary only")
        override fun send(bytes: ByteString) = writable && writes.add(bytes)
        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            check(!failCleanup)
            return true
        }
        override fun cancel() { cancelled = true; check(!failCleanup) }

        fun begin(): ByteString { client.start(); return next() }
        fun next() = requireNotNull(writes.poll(2, TimeUnit.SECONDS)) { "no outgoing frame" }
        fun receive(bytes: ByteString) = listener.onMessage(this, bytes)
        fun error() = requireNotNull(errors.poll(2, TimeUnit.SECONDS)) { "no failure callback" }
    }

    @Test fun initIsAuthenticatedOnceThenRealSamplesOnlyWithANegativeTail() = with(Fake()) {
        val first = begin()
        assertEquals("https://openspeech.bytedance.com/api/v3/sauc/bigmodel_async", request.url.toString())
        assertEquals("fake-key", request.header("X-Api-Key"))
        assertEquals("volc.seedasr.sauc.duration", request.header("X-Api-Resource-Id"))
        assertNotEquals(LabSpeechProtocol.request("fake-key").header("X-Api-Request-Id"),
            request.header("X-Api-Request-Id"))
        val config = JSONObject(String(frame(first, 0x11, 1)))
        assertEquals("pcm", config.getJSONObject("audio").getString("format"))
        assertEquals(16000, config.getJSONObject("audio").getInt("rate"))
        assertEquals("full", config.getJSONObject("request").getString("result_type"))
        assertFalse(config.toString().contains("fake-key"))

        val pcm = shortArrayOf(0x1234, -32768, -1, 3)
        client.offer(pcm, 3)
        pcm.fill(0)
        client.finish()
        client.finish()
        client.offer(shortArrayOf(42), 1)
        assertTrue(writes.isEmpty())
        receive(server())
        assertArrayEquals(byteArrayOf(0x34, 0x12, 0, -128, -1, -1), frame(next(), 0x23, -2))
        receive(server("""{"result":{"text":"错","utterances":[{"definite":true}]}}"""))
        val last = server("""{"result":{"text":"最终整句"}}""", 0x93, true)
        receive(last)
        assertEquals("最终整句", results.poll(2, TimeUnit.SECONDS))
        receive(last)
        listener.onClosed(this, 1000, "")
        assertTrue(results.isEmpty() && errors.isEmpty() && writes.isEmpty())
        assertTrue(closed)
    }

    @Test fun negativePrefixSurvivesPublicationAndDelayedKeyLoading() = with(Fake()) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        // 模拟“不要”首帧早于 start，后续音节在等待密钥时到达。录音线程重复使用相同数组。
        val buffer = shortArrayOf(1, 2)
        client.offer(buffer, 2)
        client.start {
            started.countDown()
            check(release.await(2, TimeUnit.SECONDS))
            "loaded-key"
        }
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            buffer[0] = 3
            buffer[1] = 4
            client.offer(buffer, 2)
            buffer.fill(0)
            client.finish()
            assertTrue(writes.isEmpty())
        } finally {
            release.countDown()
        }
        frame(next(), 0x11, 1)
        assertEquals("loaded-key", request.header("X-Api-Key"))
        receive(server())
        assertArrayEquals(byteArrayOf(1, 0, 2, 0, 3, 0, 4, 0), frame(next(), 0x23, -2))
        receive(server("""{"result":{"text":"不要返回"}}""", 0x93))
        assertEquals("不要返回", results.poll(2, TimeUnit.SECONDS))
        assertTrue(errors.isEmpty())
    }

    @Test fun shortUtteranceCanFinishBeforeStartAndRevokedKeyNeverUsesOldSecret() {
        with(Fake()) {
            client.offer(shortArrayOf(123), 1)
            client.finish()
            begin()
            receive(server())
            assertArrayEquals(byteArrayOf(123, 0), frame(next(), 0x23, -2))
            client.cancel()
        }
        with(Fake()) {
            client.offer(shortArrayOf(15), 1)
            client.start { null }
            error()
            assertTrue(writes.isEmpty() && results.isEmpty())
        }
    }

    @Test fun finishingWhileWaitingForKeyStillTimesOutAndNeverStartsLate() = with(Fake(90)) {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val returned = CountDownLatch(1)
        client.start {
            entered.countDown()
            resume.await(3, TimeUnit.SECONDS)
            returned.countDown()
            "late-key"
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            client.offer(shortArrayOf(1,2), 2)
            client.finish()
            assertEquals("云端识别超时", error())
        } finally { resume.countDown() }
        assertTrue(returned.await(1, TimeUnit.SECONDS))
        assertNull(writes.poll(150, TimeUnit.MILLISECONDS))
        assertTrue(results.isEmpty() && errors.isEmpty())
    }

    @Test fun cancellationDuringBacklogPreventsFurtherPacketsAndCallbacks() = with(Fake()) {
        begin()
        client.offer(ShortArray(16_000), 16_000)
        client.finish()
        receive(server())
        frame(next(), 0x21, 2)
        client.cancel()
        writes.clear()
        receive(server("""{"result":{"text":"返回"}}""", 0x93))
        listener.onFailure(this, IOException("closed"), null)
        assertTrue(cancelled)
        assertNull(writes.poll(250, TimeUnit.MILLISECONDS))
        assertTrue(results.isEmpty() && errors.isEmpty())
    }

    @Test fun socketCleanupCannotSwallowOrRepeatTheFinalOutcome() {
        with(Fake()) {
            begin()
            receive(server())
            client.offer(shortArrayOf(7),1)
            client.finish()
            frame(next(),0x23,-2)
            failCleanup = true
            val answer = server("""{"result":{"text":"返回"}}""",0x93)
            receive(answer)
            receive(answer)
            assertEquals("返回", results.poll(2, TimeUnit.SECONDS))
            assertTrue(closed && cancelled && results.isEmpty() && errors.isEmpty())
        }
        with(Fake()) {
            begin()
            failCleanup = true
            repeat(2) { listener.onFailure(this,IOException("private"),null) }
            assertEquals("云端识别不可用", error())
            assertTrue(cancelled && results.isEmpty() && errors.isEmpty())
        }
    }

    @Test fun streamingSendsBeforeFinishAndNeverEndsWithAnEmptyFrame() = with(Fake()) {
        begin()
        receive(server())
        client.offer(ShortArray(3200) { it.toShort() }, 3200)
        val first = frame(next(), 0x21, 2)
        assertEquals(3200, first.size)
        client.finish()
        val last = frame(next(), 0x23, -3)
        assertEquals(3200, last.size)
        assertEquals(1600, (last[0].toInt() and 255) + (last[1].toInt() shl 8))
        receive(server("""{"result":[{"text":"好"}]}""", 0x92))
        assertEquals("好", results.poll(2, TimeUnit.SECONDS))
        assertTrue(errors.isEmpty())
    }

    @Test fun cancelOrRevocationDropsBufferedAndLateSpeech() {
        with(Fake()) {
            begin()
            client.offer(shortArrayOf(1), 1)
            client.finish()
            client.cancel()
            receive(server())
            receive(server("""{"result":{"text":"不能返回"}}""", 0x93))
            assertTrue(cancelled && writes.isEmpty() && results.isEmpty() && errors.isEmpty())
        }
        with(Fake()) {
            begin()
            client.offer(ShortArray(3200), 3200)
            allowed = false
            receive(server())
            assertEquals("云端识别已停止", error())
            assertTrue(cancelled && writes.isEmpty() && results.isEmpty())
        }
        with(Fake()) {
            begin()
            receive(server())
            client.offer(shortArrayOf(42), 1)
            client.finish()
            next()
            allowed = false
            receive(server("""{"result":{"text":"点一下"}}""", 0x93))
            assertEquals("云端识别已停止", error())
            assertTrue(cancelled && results.isEmpty())
        }
    }

    @Test fun rejectTruncatedOversizedDuplicateAndPrematureReplies() {
        val premature = server("""{"result":{"text":"返回"}}""", 0x93)
        for (packet in listOf(
            premature, premature.substring(0, premature.size - 1),
            server("""{"code":12345,"message":"fake-key"}"""), server("fake-key", 0xf0),
            server("x".repeat(65537), gzip = true), server("x".repeat(65537)),
            byteArrayOf(0x11, 0x13).toByteString()
        )) with(Fake()) {
            begin()
            receive(packet)
            assertFalse(error().contains("fake-key"))
            receive(premature)
            assertTrue(cancelled && results.isEmpty() && errors.isEmpty() && writes.isEmpty())
        }
    }

    @Test fun failureTimeoutAndInputLimitsAreTerminal() {
        with(Fake()) {
            begin()
            listener.onFailure(this, IOException("secret raw message"), null)
            assertFalse(error().contains("secret"))
            assertTrue(cancelled)
        }
        with(Fake()) {
            begin()
            writable = false
            receive(server())
            client.offer(ShortArray(1700), 1700)
            error()
            assertTrue(cancelled)
        }
        with(Fake(50)) {
            begin()
            client.offer(shortArrayOf(1), 1)
            client.finish()
            assertEquals("云端识别超时", error())
            assertTrue(cancelled)
        }
        with(Fake()) {
            begin()
            client.offer(ShortArray(192000), 192000)
            client.offer(shortArrayOf(1), 1)
            client.finish()
            error()
            assertTrue(cancelled && results.isEmpty())
        }
        with(Fake()) {
            begin()
            client.finish()
            error()
            assertTrue(cancelled && writes.isEmpty())
        }
    }
}

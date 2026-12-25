package com.voicecontrol.app

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executor

/** 真正写测试 WAV，模拟任务排队，不用手机、不打开麦克风。 */
class TestAudioSinkTest {
    @get:Rule val folder = TemporaryFolder()
    private val tasks = ArrayDeque<Runnable>()
    private val issues = mutableListOf<TestAudioSink.Issue>()
    private val source = Any()
    private var now = 0L
    private var openings = 0
    private var free = 1_000_000_000L
    private var quota = 20_000_000_000L
    private var failed = false
    private val sink = TestAudioSink(Executor { tasks.addLast(it) }, {
        openings++
        if (failed) throw IOException("temporary test error")
        WavJournal(folder.root,limit=quota,free={free})
    }, { now }, { issues.add(it) })
    private fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    private fun offer(owner: Any = source, media: () -> Boolean? = { false }): ByteArray {
        val block = ByteBuffer.allocate(8).putLong(42L)
        sink.submit(owner,block,100 + now,8,media)
        return block.array()
    }
    private fun sizes() = folder.root.listFiles()!!.filter { it.extension == "wav" }.map { it.length() }.sorted()

    @Test fun stalledStorageDropsOnlyOverflowAndResumesWithoutTouchingTheSetting() {
        val samples = List(35) { offer() }
        assertEquals(11,tasks.size)
        assertEquals(0,openings)
        assertTrue(samples.drop(10).all { it.all { b -> b == 0.toByte() } })
        drain()
        assertTrue(samples.all { it.all { b -> b == 0.toByte() } })
        assertEquals(listOf(TestAudioSink.Issue.BUSY),issues)
        assertEquals(listOf(124L),sizes())
        offer()
        sink.finish(source)
        drain()
        assertEquals(listOf(52L,124L),sizes())
    }

    @Test fun failedOpenRetriesWithoutAnotherClickAndNeverLoopsOnEveryBlock() {
        failed = true
        val bytes = offer()
        drain()
        assertArrayEquals(ByteArray(8),bytes)
        assertEquals(listOf(TestAudioSink.Issue.SAVE_FAILED),issues)
        failed = false
        now = 2999
        repeat(10) { offer() }
        drain()
        assertEquals(1,openings)
        now = 3000
        offer()
        sink.finish(source)
        drain()
        assertEquals(listOf(52L),sizes())
        assertEquals(2,openings)
    }

    @Test fun closingARecordingDoesNotDisableTheNextOneAndLateCloseCannotEndIt() {
        val next = Any()
        repeat(3) { offer() }
        sink.finish(source)
        offer(next)
        sink.finish(source)
        offer(next)
        sink.finish(next)
        drain()
        assertEquals(listOf(60L,68L),sizes())
        assertTrue(folder.root.list()!!.all { it.endsWith(".wav") })
        assertTrue(issues.isEmpty())
    }

    @Test fun switchingToPrivateContextBreaksTheFileAndInvalidatesQueuedAudio() {
        var safe = true
        offer()
        drain()
        val bytes = offer { if (safe) false else null }
        safe = false
        drain()
        assertEquals(listOf(52L),sizes())
        assertArrayEquals(ByteArray(8),bytes)
        offer { null }
        drain()
        offer()
        sink.finish(source)
        drain()
        assertEquals(listOf(52L,52L),sizes())
        assertTrue(issues.isEmpty())
    }

    @Test fun spaceIsCheckedAgainWithoutOverwritingAnything() {
        free = 0
        offer()
        drain()
        assertEquals(listOf(TestAudioSink.Issue.SPACE),issues)
        assertTrue(sizes().isEmpty())
        now = 59000
        free = 1_000_000
        offer()
        drain()
        assertEquals(1,openings)
        now = 60000
        offer()
        sink.finish(source)
        drain()
        assertEquals(listOf(52L),sizes())
    }

    @Test fun quotaIncludesHeadersAndNextSessionRechecksCapacity() {
        quota = 52L
        offer()
        offer()
        sink.finish(source)
        drain()
        assertEquals(listOf(TestAudioSink.Issue.SPACE),issues)
        assertEquals(listOf(52L),sizes())
        offer(Any())
        drain()
        assertEquals(listOf(52L),sizes())
        val next = Any()
        quota = 130L
        offer(next)
        sink.finish(next)
        drain()
        assertEquals(listOf(52L,52L),sizes())
    }

    @Test fun manualOffDiscardsPendingBlocksAndRearmingRestartsCleanly() {
        val choice = TestAudioChoice(true) {}
        val before = choice.token
        offer { if (choice.token === before) false else null }
        choice.change(false)
        choice.change(true)
        assertNotSame(before, choice.token)
        sink.reset()
        drain()
        assertEquals(0,openings)
        offer { if (choice.token != null) true else null }
        sink.finish(source)
        drain()
        assertEquals(listOf(52L),sizes())
        assertTrue(folder.root.list()!!.single().endsWith("_media.wav"))
    }

    @Test fun aSingleOptInSurvivesCommandsBackpressureAndRestartUntilUserTurnsItOff() {
        val saves = mutableListOf<Boolean>()
        fun restart() = TestAudioChoice(saves.lastOrNull() ?: false) { saves.add(it) }
        val first = restart()
        assertNull(first.token)
        first.change(true)
        first.change(true)
        val grant = first.token
        repeat(16) { offer { if (first.token === grant) false else null } }
        sink.finish(source)
        drain()
        assertEquals(listOf(true),saves)
        assertSame(grant, first.token)
        val second = restart()
        assertNotNull(second.token)
        val newSession = Any()
        offer(newSession) { if (second.token != null) false else null }
        sink.finish(newSession)
        drain()
        assertEquals(listOf(52L,124L),sizes())
        second.change(false)
        assertEquals(listOf(true,false),saves)
        assertNull(restart().token)
    }

    @Test fun recordingANewMinuteOrMediaDoesNotEndTheSession() {
        val chunk = ByteBuffer.allocate(12800).apply { position(capacity()) }
        repeat(302) { n ->
            now += 200
            sink.submit(source,chunk,now,8) { n == 301 }
            drain()
        }
        sink.finish(source)
        drain()
        assertEquals(listOf(12844L,12844L,3840044L),sizes())
        assertTrue(issues.isEmpty())
    }
}

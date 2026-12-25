package com.voicecontrol.app

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WavJournalTest {
    @get:Rule val temp = TemporaryFolder()
    private val data = ByteArray(8)
    private val unlimited = { 9_000_000_000L }
    @Test fun bothChannelsCarryTheSameSamplePositions() {
        val dest = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        WavJournal.stereo(shortArrayOf(11,-2300),floatArrayOf(1f,-.5f),2,dest)
        WavJournal(temp.root, free=unlimited).use {
            assertTrue(it.append(data,8,1234567890123,8,true))
            assertTrue(temp.root.listFiles()!!.single().extension == "part")
        }
        val output = temp.root.listFiles()!!.single()
        assertEquals("voice_1234567890123_L8_media.wav",output.name)
        val bytes = ByteBuffer.wrap(output.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16000,bytes.getInt(24))
        assertEquals(2,bytes.getShort(22).toInt())
        assertEquals(8,bytes.getInt(40))
        assertEquals(listOf(11,32767,-2300,-16384),(44..50 step 2).map { bytes.getShort(it).toInt() })
    }

    @Test fun hardCapCountsHeadersExistingFilesAndPartialChunks() {
        File(temp.root,"old.wav").writeBytes(ByteArray(32))
        WavJournal(temp.root,136,unlimited,8).use {
            assertTrue(it.append(data,8,100,5,false))
            assertFalse(it.append(data,8,100,5,false))
            assertFalse(it.append(data,8,100,5,false))
        }
        assertEquals(136L,temp.root.listFiles()!!.sumOf { it.length() })
        assertEquals(3,temp.root.listFiles()!!.size)
    }
    @Test fun lowFreeSpaceAndInterruptedWriteNeverReplaceRecordings() {
        File(temp.root,"voice_1_L8_daily.part").writeBytes(ByteArray(54))
        WavJournal(temp.root,free={51L}).use { assertFalse(it.append(data,8,2,8,false)) }
        assertEquals(52L,File(temp.root,"voice_1_L8_daily.wav").length())
        assertEquals(1,temp.root.listFiles()!!.size)
    }
    @Test fun closesChunksOnPlaybackTransitions() {
        WavJournal(temp.root,free=unlimited).use {
            it.append(data,8,10,8,false)
            it.append(data,8,11,8,true)
        }
        assertEquals(setOf("voice_10_L8_daily.wav","voice_11_L8_media.wav"),temp.root.list()!!.toSet())
    }
}

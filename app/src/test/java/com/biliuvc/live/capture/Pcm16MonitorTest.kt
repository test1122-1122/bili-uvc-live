package com.biliuvc.live.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Pcm16MonitorTest {
    @Test
    fun measuresSignedLittleEndianSamplesAcrossChunksAndResetsOnRead() {
        val monitor = Pcm16Monitor()
        val pcm = byteArrayOf(0, -128, 0, 64, 0, -32)
        monitor.process(pcm, 2, 2)
        monitor.process(pcm, 4, 2)
        assertEquals(-6, monitor.takePeakDbfs())
        assertNull(monitor.takePeakDbfs())
        monitor.process(pcm, 0, 2)
        assertEquals(0, monitor.takePeakDbfs())
    }

    @Test
    fun muteClearsPendingPeakAndSilencesOnlyTheChunkSentToAac() {
        val monitor = Pcm16Monitor()
        val pcm = byteArrayOf(-1, 127, -1, 127, -1, 127)
        monitor.process(pcm, 0, 6)
        monitor.toggleMute()
        monitor.process(pcm, 2, 2)
        assertArrayEquals(byteArrayOf(-1, 127, 0, 0, -1, 127), pcm)
        assertNull(monitor.takePeakDbfs())
        monitor.toggleMute()
        monitor.process(pcm, 4, 2)
        assertEquals(0, monitor.takePeakDbfs())
    }
}

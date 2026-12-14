package com.biliuvc.live.capture

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class Nv12InputWriterTest {
    @Test
    fun writesOnlyActivePixelsAndCanReuseTheCodecBuffer() {
        val writer = Nv12InputWriter(4, 4)
        val destination = ByteBuffer.allocateDirect(32)
        for (seed in listOf(0, 100)) {
            val nv21 = ByteArray(26) { (it + seed).toByte() }
            val original = nv21.copyOf()
            val expected = nv21.copyOfRange(0, 16) +
                byteArrayOf(nv21[17], nv21[16], nv21[19], nv21[18],
                    nv21[21], nv21[20], nv21[23], nv21[22])

            writer.write(destination, nv21)
            assertEquals(24, destination.position())
            destination.flip()
            val actual = ByteArray(destination.remaining())
            destination.get(actual)
            assertArrayEquals(expected, actual)
            assertArrayEquals(original, nv21)
        }
    }
}

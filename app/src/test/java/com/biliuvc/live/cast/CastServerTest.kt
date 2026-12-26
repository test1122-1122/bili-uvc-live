package com.biliuvc.live.cast

import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastServerTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test
    fun hlsKeepsOnlyCompletedKeyFrameSegmentsBehindSessionPath() {
        CastServer(loopback).use { server ->
            val mux = TransportStream(44100, 2, true)
            repeat(9) { index ->
                val pts = index * 2_000_000L
                val frame = byteArrayOf(0, 0, 0, 1, 0x65, index.toByte())
                server.append(mux.video(frame, pts, true), pts, true)
                server.append(mux.audio(ByteArray(223), pts), pts, false)
            }
            val url = URL(server.hlsUrl)
            val list = url.readText()
            assertTrue(list.startsWith("#EXTM3U"))
            assertTrue(list.contains("#EXT-X-MEDIA-SEQUENCE:2\n"))
            assertEquals(6, list.lines().count { it.startsWith("#EXTINF:2.000") })
            assertFalse(list.contains("\n8.ts"))
            val bytes = URL(url, "7.ts").readBytes()
            assertEquals(0, bytes.size % 188)
            for (i in bytes.indices step 188) assertEquals(0x47, bytes[i].toInt())
            assertEquals(0, bytes[2].toInt())
            assertEquals(1, bytes[188 + 1].toInt() and 0x1f)
            for (path in listOf("0.ts", "/live.m3u8", "/wrong/live.ts")) {
                val response = URL(url, path).openConnection() as HttpURLConnection
                assertEquals(404, response.responseCode)
                response.disconnect()
            }
        }
    }

    @Test
    fun stoppingClosesLiveConnectionsAndInvalidatesTheOldPath() {
        val server = CastServer(loopback)
        val stream = URL(server.transportUrl).openConnection() as HttpURLConnection
        stream.readTimeout = 3000
        try {
            assertEquals(200, stream.responseCode)
        } finally {
            server.close()
        }
        assertEquals(-1, stream.inputStream.read())
        stream.disconnect()
        CastServer(loopback).use { restarted ->
            val oldPath = URL(server.hlsUrl).path
            val response = URL(URL(restarted.hlsUrl), oldPath).openConnection() as HttpURLConnection
            assertEquals(404, response.responseCode)
            response.disconnect()
        }
    }

    @Test
    fun packetBoundariesAndContinuitySurviveStuffing() {
        val stream = TransportStream(44100, 1, false)
        var counter = 0
        for (size in 1..400) {
            val bytes = stream.video(ByteArray(size) { 0x55 }, size * 1_000L, size == 1)
            val packets = bytes.toList().chunked(188).filter { it[2].toInt() == 1 }
            val payload = packets.flatMap { packet ->
                assertEquals(188, packet.size)
                assertEquals(counter++ and 15, packet[3].toInt() and 15)
                val pad = if (packet[3].toInt() and 32 != 0) (packet[4].toInt() and 255) + 1 else 0
                packet.drop(4 + pad)
            }
            assertEquals(20 + size, payload.size)
            assertTrue(payload.takeLast(size).all { it.toInt() == 0x55 })
        }
    }
}

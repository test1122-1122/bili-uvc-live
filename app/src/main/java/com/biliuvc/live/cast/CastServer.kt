package com.biliuvc.live.cast

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import okio.buffer
import okio.source

/** One private URL per capture. Only the encoder worker writes segments. */
internal class CastServer(val address: InetAddress) : Closeable {
    private val server = ServerSocket(0, 8, address)
    private val token = UUID.randomUUID().toString()
    private val base = "http://${address.hostAddress}:${server.localPort}/$token/"
    val hlsUrl = base + "live.m3u8"
    val transportUrl = base + "live.ts"
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val streams = CopyOnWriteArrayList<Viewer>()
    private val segments = ArrayDeque<Segment>()
    private val ready = CountDownLatch(1)
    private var sequence = 0L
    private var startUs = -1L
    private val buffer = ByteArrayOutputStream()
    private data class Segment(val number: Long, val seconds: Double, val data: ByteArray)
    private class Viewer(val socket: Socket) {
        val queue = ArrayBlockingQueue<ByteArray>(80)
        var started = false
    }

    init {
        thread(name = "cast-http", isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: java.io.IOException) { break }
                clients.add(socket)
                if (server.isClosed || clients.size > 12) {
                    clients.remove(socket)
                    socket.close()
                    continue
                }
                thread(name = "cast-viewer", isDaemon = true) {
                    try {
                        socket.use { serve(it) }
                    } catch (_: java.io.IOException) {
                        // Players routinely abandon a request when changing channels.
                    } finally {
                        clients.remove(socket)
                    }
                }
            }
        }
    }

    fun append(bytes: ByteArray, timeUs: Long, key: Boolean) {
        if (key) {
            if (startUs >= 0 && timeUs > startUs) {
                val segment = Segment(sequence++, (timeUs - startUs) / 1e6, buffer.toByteArray())
                synchronized(segments) {
                    segments.addLast(segment)
                    while (segments.size > 6) segments.removeFirst()
                }
                ready.countDown()
            }
            startUs = timeUs
            buffer.reset()
        }
        if (startUs < 0) return
        check(buffer.size() + bytes.size <= 12 * 1024 * 1024) { "等待关键帧超时，请降低码率后重试" }
        buffer.write(bytes)
        for (viewer in streams) {
            if (key) viewer.started = true
            if (viewer.started && !viewer.queue.offer(bytes)) {
                streams.remove(viewer)
                runCatching { viewer.socket.close() }
            }
        }
    }

    private fun playlist(): ByteArray = synchronized(segments) {
        buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:3")
            appendLine("#EXT-X-TARGETDURATION:4")
            appendLine("#EXT-X-MEDIA-SEQUENCE:${segments.first.number}")
            for (segment in segments) {
                appendLine(String.format(Locale.US, "#EXTINF:%.3f,", segment.seconds))
                appendLine("${segment.number}.ts")
            }
        }.toByteArray()
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.source().buffer()
        val output = socket.getOutputStream()
        val request = input.readUtf8LineStrict(2048).split(' ')
        if (request.size != 3 || request[0] !in listOf("GET", "HEAD")) return
        var remaining = 8192L
        while (true) {
            val line = input.readUtf8LineStrict(remaining)
            if (line.isEmpty()) break
            remaining -= line.length + 2
            if (remaining <= 0) return
        }
        val head = request[0] == "HEAD"
        fun reply(status: String, type: String, data: ByteArray? = null) {
            val headers = buildString {
                append("HTTP/1.1 $status\r\nContent-Type: $type\r\n")
                append("Connection: close\r\nCache-Control: no-store\r\n")
                if (data != null) append("Content-Length: ${data.size}\r\n")
                else append("transferMode.dlna.org: Streaming\r\nAccept-Ranges: none\r\n")
                append("\r\n")
            }
            output.write(headers.toByteArray())
            if (!head && data != null) output.write(data)
        }
        val path = request[1].substringBefore('?')
        val file = if (path.startsWith("/$token/")) path.removePrefix("/$token/") else ""
        when (file) {
            "live.m3u8" -> {
                if (!ready.await(10, TimeUnit.SECONDS) || server.isClosed) {
                    reply("503 Service Unavailable", "text/plain", byteArrayOf())
                } else reply("200 OK", "application/vnd.apple.mpegurl", playlist())
            }
            "live.ts" -> {
                reply("200 OK", "video/mp2t")
                if (head) return
                val viewer = Viewer(socket)
                streams.add(viewer)
                try {
                    while (!server.isClosed && !socket.isClosed) {
                        val bytes = viewer.queue.poll(6, TimeUnit.SECONDS) ?: break
                        output.write(bytes)
                    }
                } finally {
                    streams.remove(viewer)
                }
            }
            else -> {
                val segment = synchronized(segments) { segments.find { "${it.number}.ts" == file } }
                if (segment == null) reply("404 Not Found", "text/plain", byteArrayOf())
                else reply("200 OK", "video/mp2t", segment.data)
            }
        }
    }

    override fun close() {
        server.close()
        ready.countDown()
        clients.forEach { runCatching { it.close() } }
    }
}

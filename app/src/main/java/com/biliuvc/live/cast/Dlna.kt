package com.biliuvc.live.cast

import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory
import okio.buffer
import okio.source
import org.w3c.dom.Element

internal data class Renderer(val name: String, val control: URI, val service: String)

/** SSDP discovery and the UPnP AVTransport control point for the chosen LAN interface. */
internal class Dlna(private val local: InetAddress) {
    fun discover(): List<Renderer> {
        val locations = linkedSetOf<URI>()
        MulticastSocket(null).use { socket ->
            socket.bind(InetSocketAddress(local, 0))
            socket.networkInterface = NetworkInterface.getByInetAddress(local)
            socket.timeToLive = 1
            socket.soTimeout = 300
            val message = listOf(
                "M-SEARCH * HTTP/1.1", "HOST: 239.255.255.250:1900",
                "MAN: \"ssdp:discover\"", "MX: 2",
                "ST: urn:schemas-upnp-org:device:MediaRenderer:1", "", ""
            ).joinToString("\r\n").toByteArray()
            val group = InetAddress.getByName("239.255.255.250")
            repeat(2) { socket.send(DatagramPacket(message, message.size, group, 1900)) }
            val deadline = System.nanoTime() + 2_700_000_000L
            while (System.nanoTime() < deadline && locations.size < 12) {
                val packet = DatagramPacket(ByteArray(4096), 4096)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val location = String(packet.data, 0, packet.length, Charsets.ISO_8859_1)
                    .lineSequence().firstOrNull { it.startsWith("location:", true) }
                    ?.substringAfter(':')?.trim() ?: continue
                val uri = runCatching { URI(location) }.getOrNull() ?: continue
                if (uri.scheme == "http" && uri.host == packet.address.hostAddress &&
                    packet.address is Inet4Address && packet.address != local &&
                    !packet.address.isLoopbackAddress && !packet.address.isAnyLocalAddress &&
                    !packet.address.isMulticastAddress && !packet.address.isLinkLocalAddress
                ) locations.add(uri)
            }
        }
        return locations.mapNotNull { location ->
            if (Thread.currentThread().isInterrupted) return emptyList()
            runCatching { describe(location, request(location)) }.getOrNull()
        }.distinctBy { it.control }
    }

    internal fun describe(location: URI, xml: String): Renderer? {
        require(!xml.contains("<!DOCTYPE", ignoreCase = true))
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))
        val name = doc.getElementsByTagNameNS("*", "friendlyName").item(0)?.textContent?.trim()
        val base = doc.getElementsByTagNameNS("*", "URLBase").item(0)?.textContent?.trim()
        val services = doc.getElementsByTagNameNS("*", "service")
        for (i in 0 until services.length) {
            val element = services.item(i) as Element
            fun field(key: String) = element.getElementsByTagNameNS("*", key).item(0)?.textContent?.trim()
            val type = field("serviceType") ?: continue
            if (!type.matches(Regex("urn:schemas-upnp-org:service:AVTransport:[0-9]+"))) continue
            val path = field("controlURL") ?: continue
            val control = location.resolve(base ?: location.toString()).resolve(path)
            if (control.scheme == "http" && control.host == location.host) {
                return Renderer(name?.take(80) ?: location.host, control, type)
            }
        }
        return null
    }

    fun play(renderer: Renderer, url: String) {
        val metadata = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="1" parentID="0" restricted="1"><dc:title>BiliUVC Live</dc:title><upnp:class>object.item.videoItem.videoBroadcast</upnp:class><res protocolInfo="http-get:*:video/mp2t:*">$url</res></item></DIDL-Lite>"""
        val escaped = metadata.replace("<", "&lt;").replace(">", "&gt;")
        action(renderer, "SetAVTransportURI",
            "<CurrentURI>$url</CurrentURI><CurrentURIMetaData>$escaped</CurrentURIMetaData>")
        action(renderer, "Play", "<Speed>1</Speed>")
    }

    private fun action(renderer: Renderer, name: String, arguments: String) {
        val service = renderer.service
        val body = """<?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
            <s:Body><u:$name xmlns:u="$service"><InstanceID>0</InstanceID>$arguments</u:$name></s:Body>
            </s:Envelope>""".trimIndent()
        request(renderer.control, "$service#$name", body.toByteArray())
    }

    // Device-local HTTP only. Never follow redirects or send account credentials.
    private fun request(uri: URI, action: String? = null, body: ByteArray = byteArrayOf()): String {
        val port = if (uri.port < 0) 80 else uri.port
        val path = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
        Socket().use { socket ->
            socket.bind(InetSocketAddress(local, 0))
            socket.connect(InetSocketAddress(uri.host, port), 1800)
            socket.soTimeout = 3000
            val headers = buildString {
                append(if (action == null) "GET " else "POST ")
                append("$path HTTP/1.1\r\nHost: ${uri.host}:$port\r\nConnection: close\r\n")
                if (action != null) {
                    append("Content-Type: text/xml; charset=\"utf-8\"\r\nSOAPAction: \"$action\"\r\n")
                    append("Content-Length: ${body.size}\r\n")
                }
                append("\r\n")
            }
            val output = socket.getOutputStream()
            output.write(headers.toByteArray())
            output.write(body)
            val input = socket.source().buffer()
            input.timeout().deadline(5, java.util.concurrent.TimeUnit.SECONDS)
            val status = input.readUtf8LineStrict(1024).split(' ').getOrNull(1)?.toIntOrNull()
            check(status != null && status in 200..299) { "设备返回 HTTP $status" }
            if (action != null) return ""
            var length: Long? = null
            var chunked = false
            var headerCount = 0
            while (true) {
                val line = input.readUtf8LineStrict(4096)
                if (line.isEmpty()) break
                require(++headerCount <= 64)
                val value = line.substringAfter(':').trim()
                when (line.substringBefore(':').lowercase()) {
                    "content-length" -> length = value.toLong()
                    "transfer-encoding" -> chunked = value.equals("chunked", true)
                }
            }
            val max = 512L * 1024
            val data = okio.Buffer()
            if (chunked) {
                while (true) {
                    val count = input.readUtf8LineStrict(128).substringBefore(';').trim().toLong(16)
                    if (count == 0L) break
                    require(count in 1..(max - data.size))
                    input.readFully(data, count)
                    require(input.readUtf8LineStrict(2).isEmpty())
                }
            } else if (length != null) {
                require(length in 1..max)
                input.readFully(data, length)
            } else {
                while (input.read(data, 8192) != -1L) require(data.size <= max)
            }
            return data.readUtf8()
        }
    }
}

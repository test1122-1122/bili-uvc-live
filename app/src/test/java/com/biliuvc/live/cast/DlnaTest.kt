package com.biliuvc.live.cast

import java.net.InetAddress
import java.net.URI
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val client = Dlna(local)
    private val description = """
        <root xmlns="urn:schemas-upnp-org:device-1-0"><device>
          <friendlyName>客厅电视</friendlyName>
          <serviceList><service>
            <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
            <controlURL>../av/control</controlURL>
          </service></serviceList>
        </device></root>
    """.trimIndent()

    @Test
    fun resolvesRelativeServiceAndSendsUriBeforePlay() {
        MockWebServer().use { server ->
            server.start(local, 0)
            repeat(2) { server.enqueue(MockResponse().setBody("")) }
            val device = checkNotNull(client.describe(URI("http://127.0.0.1:${server.port}/dir/tv.xml"), description))
            assertEquals("客厅电视", device.name)
            val address = "http://192.168.1.5:9191/private/live.ts"
            client.play(device, address)
            val first = server.takeRequest()
            assertEquals("/av/control", first.path)
            assertTrue(first.getHeader("SOAPAction")!!.contains("#SetAVTransportURI"))
            assertTrue(first.body.readUtf8().contains("<CurrentURI>$address</CurrentURI>"))
            val play = server.takeRequest()
            assertTrue(play.getHeader("SOAPAction")!!.contains("#Play"))
            assertTrue(play.body.readUtf8().contains("<Speed>1</Speed>"))
        }
    }

    @Test
    fun ignoresControlUrlsPointingAtAnotherHost() {
        val xml = description.replace("../av/control", "http://192.168.1.99/control")
        assertNull(client.describe(URI("http://192.168.1.10/device.xml"), xml))
    }
}

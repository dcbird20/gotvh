package io.gotvh.tv.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import java.net.Socket

class TvLinkTest {
    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")

    @Test fun requestSurvivesTheWire() {
        val r = PlayRequest(PlayRequest.Kind.Recording, "0a1b2c", 90_000)
        assertEquals(r, PlayRequest.parse(r.toJson()))
    }

    @Test fun junkIsRefused() {
        assertNull(PlayRequest.parse("POST / HTTP/1.1"))
        assertNull(PlayRequest.parse("""{"gotvh":2,"kind":"live","id":"abc"}"""))
        assertNull(PlayRequest.parse("""{"gotvh":1,"kind":"url","id":"abc"}"""))
        assertNull(PlayRequest.parse("""{"gotvh":1,"kind":"live","id":"http://evil/x"}"""))
    }

    @Test fun onlyTheLocalNetworkMayAsk() {
        assertEquals(true, isLocalPeer(InetAddress.getByName("192.168.1.20")))
        assertEquals(true, isLocalPeer(InetAddress.getByName("fd00::1")))
        assertEquals(false, isLocalPeer(InetAddress.getByName("8.8.8.8")))
    }

    @Test fun phoneAndTvTalk() {
        var got: PlayRequest? = null
        val server = TvLinkServer { got = it; if (it.id == "missing") "No such channel" else null }
        val port = server.start()
        try {
            val r = PlayRequest(PlayRequest.Kind.Live, "abc123")
            assertNull(sendToTv(loopback, port, r))
            assertEquals(r, got)
            assertEquals("No such channel", sendToTv(loopback, port, r.copy(id = "missing")))
            // A web page posting at the port gets nothing back and plays nothing.
            got = null
            Socket(loopback, port).use {
                it.getOutputStream().write("POST / HTTP/1.1\r\n\r\n${r.toJson()}\n".toByteArray())
                val reply = runCatching { it.getInputStream().read() }.getOrDefault(-1)
                assertEquals(-1, reply)
            }
            assertNull(got)
        } finally {
            server.stop()
        }
    }

    @Test fun thePhoneFindsTheTv() {
        val port = java.net.DatagramSocket(0).use { it.localPort }
        val beacon = TvBeacon("Family Room", 4321, port)
        val found = java.util.concurrent.LinkedBlockingQueue<List<Tv>>()
        val search = TvSearch({ found.put(it) }, port) { listOf(loopback) }
        beacon.start()
        search.start()
        try {
            assertEquals(listOf(Tv("Family Room", loopback, 4321)), found.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            search.stop()
            beacon.stop()
        }
    }
}

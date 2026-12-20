package io.gotvh.tv.cast

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import kotlin.concurrent.thread

/*
 * How the phone finds TVs: it broadcasts a question on the home network and every open GoTVH TV app
 * answers with its name and the port of its link server. (Android's own service discovery accepted
 * the TV's registration on some sets and then never announced it.)
 */

const val BEACON_PORT = 47800
private val QUESTION = "gotvh?1".toByteArray()

/** A TV running GoTVH, found on the network. */
data class Tv(val name: String, val host: InetAddress, val port: Int)

/** The TV's side: answers the question with where to send things. */
class TvBeacon(private val name: String, private val linkPort: Int, private val beaconPort: Int = BEACON_PORT) {
    private var socket: DatagramSocket? = null

    fun start() {
        val s = DatagramSocket(null).apply {
            reuseAddress = true
            bind(InetSocketAddress(beaconPort))
        }
        socket = s
        thread(isDaemon = true, name = "tv-beacon") {
            val answer = JSONObject().put("gotvh", PlayRequest.VERSION).put("name", name.take(60))
                .put("port", linkPort).toString().toByteArray()
            val buffer = ByteArray(64)
            while (!s.isClosed) {
                try {
                    val p = DatagramPacket(buffer, buffer.size)
                    s.receive(p)
                    if (isLocalPeer(p.address) && buffer.copyOf(p.length).contentEquals(QUESTION)) {
                        s.send(DatagramPacket(answer, answer.size, p.socketAddress))
                    }
                } catch (e: IOException) {
                    // Closed, or one bad packet: carry on until closed.
                }
            }
        }
    }

    fun stop() {
        socket?.close()
        socket = null
    }
}

/** The broadcast address of each network this device is on. */
private fun broadcastAddresses(): List<InetAddress> = runCatching {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { i -> i.interfaceAddresses.mapNotNull { it.broadcast } }
}.getOrDefault(emptyList()) + InetAddress.getByName("255.255.255.255")

/** The phone's side: keeps asking until [stop]. [onChange] is called on the search thread. */
class TvSearch(
    private val onChange: (List<Tv>) -> Unit,
    private val beaconPort: Int = BEACON_PORT,
    private val targets: () -> List<InetAddress> = ::broadcastAddresses,
) {
    @Volatile private var socket: DatagramSocket? = null

    fun start() {
        val s = DatagramSocket().apply { broadcast = true; soTimeout = 300 }
        socket = s
        thread(isDaemon = true, name = "tv-search") {
            val found = LinkedHashMap<InetAddress, Tv>()
            val buffer = ByteArray(512)
            var askAt = 0L
            while (!s.isClosed) {
                if (System.currentTimeMillis() >= askAt) {
                    askAt = System.currentTimeMillis() + 1500
                    // A network that refuses one address mustn't stop the others.
                    targets().forEach { runCatching { s.send(DatagramPacket(QUESTION, QUESTION.size, it, beaconPort)) } }
                }
                try {
                    val p = DatagramPacket(buffer, buffer.size)
                    s.receive(p)
                    val o = JSONObject(String(buffer, 0, p.length))
                    val port = o.optInt("port")
                    if (o.optInt("gotvh") != PlayRequest.VERSION || port !in 1..65535) continue
                    val tv = Tv(o.optString("name").ifBlank { "TV" }, p.address, port)
                    if (found.put(p.address, tv) != tv) onChange(found.values.toList())
                } catch (e: IOException) {
                    // Nothing yet.
                } catch (e: JSONException) {
                    // Something else using the port.
                }
            }
        }
    }

    fun stop() {
        socket?.close()
        socket = null
    }
}

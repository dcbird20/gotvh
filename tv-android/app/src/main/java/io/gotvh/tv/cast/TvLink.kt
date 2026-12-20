package io.gotvh.tv.cast

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/*
 * "Play on TV": the phone tells the GoTVH app on a TV what to play. The TV then plays it with its
 * own player and sign-in, so only ids cross the network, never addresses or passwords.
 *
 * One line of JSON each way over TCP on the home network. The TV advertises itself with mDNS while
 * it is open (see TvDiscovery).
 */

/** What to play: a live channel or a recording, by its Tvheadend id. */
data class PlayRequest(val kind: Kind, val id: String, val positionMs: Long = 0) {
    enum class Kind(val wire: String) { Live("live"), Recording("recording") }

    fun toJson(): String = JSONObject().put("gotvh", VERSION).put("kind", kind.wire).put("id", id)
        .put("positionMs", positionMs).toString()

    companion object {
        const val VERSION = 1

        /** Null when [line] isn't a request this version understands. */
        fun parse(line: String): PlayRequest? = try {
            val o = JSONObject(line)
            val kind = Kind.entries.firstOrNull { it.wire == o.optString("kind") }
            val id = o.optString("id")
            if (o.optInt("gotvh") != VERSION || kind == null || !ID.matches(id)) null
            else PlayRequest(kind, id, o.optLong("positionMs").coerceAtLeast(0))
        } catch (e: JSONException) {
            null
        }

        private val ID = Regex("[A-Za-z0-9_-]{1,64}")
    }
}

private const val MAX_LINE = 1024

/** A line of at most [MAX_LINE] bytes; null if longer or the other end closed early. */
private fun InputStream.readShortLine(): String? {
    val out = java.io.ByteArrayOutputStream()
    while (out.size() <= MAX_LINE) {
        val b = read()
        if (b < 0) return null
        if (b == '\n'.code) return out.toString("UTF-8")
        out.write(b)
    }
    return null
}

/** Only devices on the local network may ask. */
internal fun isLocalPeer(a: InetAddress): Boolean =
    a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress ||
        (a is Inet6Address && (a.address[0].toInt() and 0xfe) == 0xfc)

/**
 * The TV's end. [handle] runs on the server's thread and returns null when it started playing, or
 * a message to show on the phone.
 */
class TvLinkServer(private val handle: (PlayRequest) -> String?) {
    private var socket: ServerSocket? = null

    /** Starts listening on a free port and returns it. */
    fun start(): Int {
        val s = ServerSocket(0)
        socket = s
        Thread({
            while (!s.isClosed) {
                val peer = try { s.accept() } catch (e: IOException) { break }
                serve(peer)
            }
        }, "tv-link").apply { isDaemon = true }.start()
        return s.localPort
    }

    fun stop() {
        runCatching { socket?.close() }
        socket = null
    }

    private fun serve(peer: Socket) {
        try {
            peer.use { p ->
                if (!isLocalPeer(p.inetAddress)) return
                p.soTimeout = 3000
                // Anything but a request on the first line (a web page's POST, say) gets no answer.
                val request = p.getInputStream().readShortLine()?.let { PlayRequest.parse(it) } ?: return
                val error = handle(request)
                val reply = JSONObject().put("ok", error == null).put("error", error.orEmpty())
                p.getOutputStream().write((reply.toString() + "\n").toByteArray())
            }
        } catch (e: IOException) {
            // The phone went away; nothing to do.
        }
    }
}

/** The phone's end. Blocking. Null when the TV started playing, else what to tell the viewer. */
fun sendToTv(host: InetAddress, port: Int, request: PlayRequest): String? = try {
    Socket().use { s ->
        s.connect(InetSocketAddress(host, port), 4000)
        s.soTimeout = 10_000
        s.getOutputStream().write((request.toJson() + "\n").toByteArray())
        val reply = s.getInputStream().readShortLine()?.let { JSONObject(it) }
        when {
            reply == null -> "The TV didn't answer."
            reply.optBoolean("ok") -> null
            else -> reply.optString("error").ifEmpty { "The TV couldn't play that." }
        }
    }
} catch (e: IOException) {
    "Couldn't reach the TV. Is GoTVH still open on it?"
} catch (e: JSONException) {
    "The TV didn't answer properly."
}

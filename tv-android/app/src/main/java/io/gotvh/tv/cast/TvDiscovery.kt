package io.gotvh.tv.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.net.InetAddress

private const val SERVICE_TYPE = "_gotvh._tcp."

/** A TV running GoTVH, found on the network. */
data class Tv(val name: String, val host: InetAddress, val port: Int)

/** The TV's side of discovery: announce the link server's port while the app is open. */
class TvAdvertiser(private val context: Context) {
    private var listener: NsdManager.RegistrationListener? = null

    fun start(port: Int) {
        stop()
        val info = NsdServiceInfo().apply {
            serviceName = Settings.Global.getString(context.contentResolver, "device_name")?.takeIf { it.isNotBlank() } ?: Build.MODEL
            serviceType = SERVICE_TYPE
            setPort(port)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) {}
        }
        context.getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        listener = l
    }

    fun stop() {
        val l = listener ?: return
        listener = null
        runCatching { context.getSystemService(NsdManager::class.java).unregisterService(l) }
    }
}

/**
 * The phone's side: look for TVs while the picker is open. [onChange] is called on the main thread
 * with every TV found so far.
 */
class TvBrowser(context: Context, private val onChange: (List<Tv>) -> Unit) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val found = LinkedHashMap<String, Tv>()
    /** Android resolves one service at a time, so the rest wait here. */
    private val waiting = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var stopped = false

    private val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) {}
        override fun onDiscoveryStopped(type: String) {}
        override fun onStartDiscoveryFailed(type: String, error: Int) {}
        override fun onStopDiscoveryFailed(type: String, error: Int) {}
        override fun onServiceFound(info: NsdServiceInfo) {
            main.post { waiting.add(info); resolveNext() }
        }
        override fun onServiceLost(info: NsdServiceInfo) {
            main.post { if (!stopped && found.remove(info.serviceName) != null) onChange(found.values.toList()) }
        }
    }

    fun start() = nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)

    fun stop() {
        stopped = true
        runCatching { nsd.stopServiceDiscovery(listener) }
    }

    @Suppress("DEPRECATION") // the replacement needs Android 14
    private fun resolveNext() {
        if (resolving || stopped) return
        val next = waiting.removeFirstOrNull() ?: return
        resolving = true
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) {
                main.post { resolving = false; resolveNext() }
            }
            override fun onServiceResolved(info: NsdServiceInfo) {
                main.post {
                    resolving = false
                    val host = info.host
                    if (!stopped && host != null) {
                        found[info.serviceName] = Tv(info.serviceName, host, info.port)
                        onChange(found.values.toList())
                    }
                    resolveNext()
                }
            }
        })
    }
}

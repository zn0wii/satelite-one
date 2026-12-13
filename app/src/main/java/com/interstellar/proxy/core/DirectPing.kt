package com.interstellar.proxy.core

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.interstellar.proxy.InterstellarApplication
import com.interstellar.proxy.data.model.ServerDns
import com.interstellar.proxy.data.model.isIpLiteral
import kotlinx.coroutines.delay
import okhttp3.Dns
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * TCP-connect ping that stays off the app's own VPN.
 *
 * While the VPN is up the process's default network IS the tun: a plain
 * [Socket.connect] completes against the local tun stack (hev bridge /
 * sing-box accept the handshake before dialing upstream), so every node
 * "pings" ~3-4ms no matter where it lives. Under mihomo it is worse — DNS
 * through the tunnel is fake-ip, so node domains resolve to unroutable
 * 198.18.x.x before the connect even starts.
 *
 * So: resolve AND dial through the tracked physical (non-VPN) network —
 * network-bound sockets bypass the tun entirely. With no network tracked
 * (VPN off, or the tracker failed to register) this degrades to a plain
 * socket, which measures the same thing in that state.
 */
object DirectPing {
    /**
     * Share of a hinted ping's budget the subscription's resolvers get; the
     * rest stays for the handshake and, should they stay silent, the
     * system-resolver fallback.
     */
    private const val LOOKUP_BUDGET_SHARE = 0.6

    /**
     * Elapsed ms for a TCP connect to [host]:[port]. For a plain node the
     * timing includes DNS, matching the pre-existing plain-socket behavior;
     * a node carrying [serverDns] is resolved up front and only the handshake
     * is timed. Throws on failure — callers classify (timeout / refused /
     * unknown-host / …).
     *
     * [serverDns] is the subscription's own answer for how to resolve a node
     * server (see `ProxyNode.serverDns`): a server named by a hostname only
     * the subscription's resolvers know is resolved through those first — the
     * system resolver has never heard of an airport's private names — and
     * through the system resolver only when they give no address.
     */
    fun tcpConnect(host: String, port: Int, timeoutMs: Int, serverDns: ServerDns? = null): Int {
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + timeoutMs
        val network = PhysicalNetwork.current

        val hinted = serverDns?.takeIf { !isIpLiteral(host) }
        var addresses: List<InetAddress>? = null
        if (hinted != null) {
            val budget = ((deadline - System.currentTimeMillis()) * LOOKUP_BUDGET_SHARE).toLong()
            addresses = NodeDns.resolveWithHint(hinted, host, budget, PhysicalNetwork.link(network))
            if (addresses.isNullOrEmpty()) {
                // The subscription's resolvers gave no address — the system
                // resolver still gets its chance.
                addresses = network?.let { net ->
                    runCatching { net.getAllByName(host).toList() }.getOrNull()
                }
            }
        }
        // only the handshake is timed when the server was resolved up front
        val handshakeAt = if (hinted != null) System.currentTimeMillis() else startedAt

        if (addresses != null) {
            connectEach(network, addresses, port, deadline)
        } else {
            // resolve on the same network we dial on, else mihomo's fake-ip DNS
            // (which only the tunnel sees) hands back a 198.18.x.x address
            val address = network?.let { net ->
                net.getAllByName(host).firstOrNull() ?: throw UnknownHostException(host)
            }
            val socket = network?.socketFactory?.createSocket() ?: Socket()
            try {
                handshake(
                    socket,
                    if (address != null) InetSocketAddress(address, port) else InetSocketAddress(host, port),
                    remaining(deadline),
                )
            } finally {
                runCatching { socket.close() }
            }
        }
        return (System.currentTimeMillis() - handshakeAt).toInt()
    }

    private fun remaining(deadline: Long): Int = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)

    private fun handshake(socket: Socket, target: InetSocketAddress, timeoutMs: Int) {
        socket.tcpNoDelay = true
        socket.connect(target, timeoutMs)
    }

    /**
     * Handshake with the first of [addresses] that accepts. Each gets an equal
     * share of what is left of [deadline], so one black-holing address can't
     * starve the others.
     */
    private fun connectEach(network: Network?, addresses: List<InetAddress>, port: Int, deadline: Long) {
        var last: IOException? = null
        for ((index, address) in addresses.withIndex()) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val share = (remaining / (addresses.size - index)).toInt().coerceAtLeast(1)
            val socket = network?.socketFactory?.createSocket() ?: Socket()
            try {
                handshake(socket, InetSocketAddress(address, port), share)
                return
            } catch (e: IOException) {
                last = e
            } finally {
                runCatching { socket.close() }
            }
        }
        throw last ?: SocketTimeoutException("timeout")
    }

    /**
     * Idempotent kick of the network tracker; optionally wait for the first
     * callback so an early sweep doesn't fall back to tun-routed sockets.
     */
    suspend fun warmup(waitMs: Long = 0): Network? = PhysicalNetwork.await(waitMs)
}

/**
 * Best physical (non-VPN) network. The request keeps its default
 * capabilities — NOT_VPN included — so the VPN itself never matches; several
 * physical nets may (wifi + cell), so keep the underlay-likely best by
 * transport rank, mirroring what best-matching would pick on API 31+.
 * Registered once per process and never unregistered — it is a cheap,
 * process-wide listen used by every ping sweep.
 */
private object PhysicalNetwork {
    @Volatile
    var current: Network? = null
        private set

    @Volatile
    private var registered = false

    private val available = java.util.concurrent.ConcurrentHashMap<Network, Int>()

    /**
     * Resolvers of node servers are reached over the same physical network
     * the ping dials on: through the tun, a plain DNS packet is hijacked into
     * the core's own resolver and never reaches the subscription's.
     */
    fun link(network: Network?): NodeDns.Link = if (network == null) NodeDns.Link.Default else object : NodeDns.Link {
        override fun tcp() = network.socketFactory.createSocket()

        // an unbound socket first, then bound to the network — the only way to
        // keep a datagram off the tun (Network has no datagram socket factory)
        override fun udp(): DatagramSocket = DatagramSocket(null).also { network.bindSocket(it) }

        override fun resolve(name: String): List<InetAddress>? =
            runCatching { network.getAllByName(name).toList() }.getOrNull()

        override fun https(url: String, query: ByteArray, budgetMs: Long): ByteArray? =
            NodeDns.httpsExchange(url, query, budgetMs) {
                socketFactory(network.socketFactory)
                dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        resolve(hostname) ?: throw java.net.UnknownHostException(hostname)
                })
            }
    }

    suspend fun await(waitMs: Long): Network? {
        register()
        if (waitMs <= 0 || current != null) return current
        val deadline = System.currentTimeMillis() + waitMs
        while (current == null && System.currentTimeMillis() < deadline) delay(50)
        return current
    }

    private fun register() {
        if (registered) return
        synchronized(this) {
            if (registered) return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    available[network] =
                        rank(InterstellarApplication.connectivity.getNetworkCapabilities(network))
                    recompute()
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    available[network] = rank(caps)
                    recompute()
                }

                override fun onLost(network: Network) {
                    available.remove(network)
                    recompute()
                }
            }
            runCatching {
                InterstellarApplication.connectivity.registerNetworkCallback(
                    NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    callback,
                )
            }.onSuccess { registered = true }
        }
    }

    private fun recompute() {
        current = available.entries.minByOrNull { it.value }?.key
    }

    /** Underlay preference: wired > wifi > cell > anything else. */
    private fun rank(caps: NetworkCapabilities?): Int = when {
        caps == null -> 5
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 0
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 1
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
        else -> 3
    }
}

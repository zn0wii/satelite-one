package com.interstellar.proxy.core

import com.interstellar.proxy.data.model.DnsServerSpec
import com.interstellar.proxy.data.model.DnsTransport
import com.interstellar.proxy.data.model.ServerDns
import com.interstellar.proxy.data.model.isIpLiteral
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.DataOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.ThreadLocalRandom

/**
 * Resolving node server hostnames the way their subscription says to —
 * outside any core.
 *
 * The cores resolve these names themselves (see `ProxyNode.serverDns`); the
 * app needs the same answers for the work it does with its own sockets — the
 * nodes page TCP ping and smart switch's ranking pre-filter — where the
 * system resolver answers NXDOMAIN for an airport's private hostnames and
 * every such node looks dead.
 *
 * Minimal DNS wire implementation: UDP, TCP and DNS-over-HTTPS.
 */
object NodeDns {
    /**
     * Where to reach the resolvers from. The default link uses the process's
     * own sockets; on Android [DirectPing] binds every socket to the tracked
     * physical network, so queries never ride into the VPN tun (where a
     * plain DNS packet is hijacked into the core's own resolver).
     */
    interface Link {
        fun tcp(): Socket = Socket()

        fun udp(): DatagramSocket = DatagramSocket()

        /** Where to reach a resolver named by a hostname. */
        fun resolve(name: String): List<InetAddress>? =
            runCatching { InetAddress.getAllByName(name).toList() }.getOrNull()

        /** POST an `application/dns-message` body to a DNS-over-HTTPS resolver; null on failure. */
        fun https(url: String, query: ByteArray, budgetMs: Long): ByteArray? =
            httpsExchange(url, query, budgetMs)

        object Default : Link
    }

    private const val QTYPE_A = 1
    private const val QTYPE_AAAA = 28

    /** A DNS answer larger than this is not a response to an A/AAAA question. */
    private const val MAX_RESPONSE_BYTES = 64 * 1024

    /** Upper bound on labels + pointers followed while skipping one name. */
    private const val MAX_NAME_STEPS = 128
    private const val CACHE_TTL_MS = 30_000L
    private const val MAX_CACHE_ENTRIES = 1024

    private data class Cached(val at: Long, val addresses: List<InetAddress>)

    private val cache = ConcurrentHashMap<String, Cached>()

    /**
     * Addresses of [host] as [hint]'s resolvers answer it, IPv4 first — the
     * resolvers are tried in [ServerDns.rankedSpecs] order and together get at
     * most [budgetMs]. Null when none of them answered. Answers are remembered
     * briefly: one ping run usually names the same server many times.
     */
    fun resolveWithHint(hint: ServerDns, host: String, budgetMs: Long, link: Link = Link.Default): List<InetAddress>? {
        // A pinned address needs no lookup.
        hint.host?.trim()?.takeIf(::isIpLiteral)?.let { pinned ->
            runCatching { InetAddress.getByName(pinned) }.getOrNull()?.let { return listOf(it) }
        }
        val specs = hint.rankedSpecs()
        if (specs.isEmpty()) return null
        val cacheKey = "$host|${specs.joinToString(",") { it.key() }}"
        cache[cacheKey]?.let { entry ->
            if (System.currentTimeMillis() - entry.at < CACHE_TTL_MS) return entry.addresses
            cache.remove(cacheKey, entry)
        }
        val deadline = System.currentTimeMillis() + budgetMs
        for (spec in specs) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val addresses = ask(spec, host, remaining.toInt(), link)
            if (!addresses.isNullOrEmpty()) {
                remember(cacheKey, addresses)
                return addresses
            }
        }
        return null
    }

    /**
     * Asks for A, and for AAAA only when A came back empty (an IPv6-only
     * server). Both questions share [budgetMs]. Null when the resolver could
     * not be asked (the next one is tried); an empty list is a valid "no such
     * records".
     */
    private fun ask(spec: DnsServerSpec, host: String, budgetMs: Int, link: Link): List<InetAddress>? {
        val deadline = System.currentTimeMillis() + budgetMs
        fun left() = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
        val v4 = query(spec, host, QTYPE_A, left(), link) ?: return null
        if (v4.isNotEmpty()) return v4
        return query(spec, host, QTYPE_AAAA, left(), link) ?: return null
    }

    private fun query(spec: DnsServerSpec, host: String, qtype: Int, budgetMs: Int, link: Link): List<InetAddress>? {
        val queryId = ThreadLocalRandom.current().nextInt(0x10000)
        val query = buildQuery(queryId, host, qtype) ?: return null
        return when (spec.transport) {
            DnsTransport.UDP -> sendUdp(resolverAddress(spec, link) ?: return null, query, queryId, budgetMs, link)
            DnsTransport.TCP -> sendTcp(resolverAddress(spec, link) ?: return null, query, queryId, budgetMs, link)
            DnsTransport.HTTPS -> parseAddresses(link.https(spec.url, query, budgetMs.toLong()) ?: return null, queryId)
            // No DNS-over-TLS / QUIC client in this app: such a resolver is
            // skipped and the next one tried.
            DnsTransport.TLS, DnsTransport.QUIC -> null
        }
    }

    /** Where to reach a resolver: its address when it is an IP literal, else the system resolver's answer for its name. */
    private fun resolverAddress(spec: DnsServerSpec, link: Link): InetSocketAddress? {
        if (spec.hostIsIp) {
            val address = runCatching { InetAddress.getByName(spec.host) }.getOrNull() ?: return null
            return InetSocketAddress(address, spec.portOrDefault)
        }
        return link.resolve(spec.host)?.firstOrNull()?.let { InetSocketAddress(it, spec.portOrDefault) }
    }

    private fun sendUdp(resolver: InetSocketAddress, query: ByteArray, queryId: Int, budgetMs: Int, link: Link): List<InetAddress>? =
        runCatching {
            // A fresh socket per question, connected to the resolver: the
            // reply has to come from the port that was asked.
            link.udp().use { socket ->
                socket.soTimeout = budgetMs
                socket.connect(resolver)
                socket.send(DatagramPacket(query, query.size))
                val buffer = ByteArray(1500)
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                parseAddresses(buffer.copyOf(packet.length), queryId)
            }
        }.getOrNull()

    private fun sendTcp(resolver: InetSocketAddress, query: ByteArray, queryId: Int, budgetMs: Int, link: Link): List<InetAddress>? =
        runCatching {
            link.tcp().use { socket ->
                socket.connect(resolver, budgetMs)
                socket.soTimeout = budgetMs
                val framed = ByteArray(query.size + 2)
                framed[0] = ((query.size ushr 8) and 0xFF).toByte()
                framed[1] = (query.size and 0xFF).toByte()
                query.copyInto(framed, 2)
                socket.getOutputStream().apply { write(framed); flush() }
                val input = socket.getInputStream()
                val lenBytes = readFully(input, 2) ?: return null
                val length = ((lenBytes[0].toInt() and 0xFF) shl 8) or (lenBytes[1].toInt() and 0xFF)
                parseAddresses(readFully(input, length) ?: return null, queryId)
            }
        }.getOrNull()

    private fun readFully(input: InputStream, length: Int): ByteArray? {
        if (length <= 0 || length > MAX_RESPONSE_BYTES) return null
        val buffer = ByteArray(length)
        var read = 0
        while (read < length) {
            val count = input.read(buffer, read, length - read)
            if (count < 0) return null
            read += count
        }
        return buffer
    }

    /**
     * DNS-over-HTTPS (`application/dns-message`) POST. [configure] lets the
     * caller bind the exchange to a specific network.
     */
    fun httpsExchange(url: String, query: ByteArray, budgetMs: Long, configure: OkHttpClient.Builder.() -> Unit = {}): ByteArray? =
        runCatching {
            val client = OkHttpClient.Builder()
                .connectTimeout(budgetMs, TimeUnit.MILLISECONDS)
                .readTimeout(budgetMs, TimeUnit.MILLISECONDS)
                // covers the response body too
                .callTimeout(budgetMs, TimeUnit.MILLISECONDS)
                .apply(configure)
                .build()
            val request = Request.Builder()
                .url(url)
                .post(query.toRequestBody("application/dns-message".toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                body.byteStream().use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(4096)
                    while (out.size() < MAX_RESPONSE_BYTES) {
                        val count = input.read(chunk)
                        if (count < 0) break
                        out.write(chunk, 0, count)
                    }
                    out.toByteArray()
                }
            }
        }.getOrNull()

    private fun remember(key: String, addresses: List<InetAddress>) {
        if (cache.size >= MAX_CACHE_ENTRIES) {
            val now = System.currentTimeMillis()
            cache.entries.removeIf { now - it.value.at >= CACHE_TTL_MS }
            if (cache.size >= MAX_CACHE_ENTRIES) cache.clear()
        }
        cache[key] = Cached(System.currentTimeMillis(), addresses)
    }

    /** DNS query packet for `host`: one question, recursion desired. */
    internal fun buildQuery(queryId: Int, host: String, qtype: Int): ByteArray? {
        // DNS names are case-insensitive; send the form every resolver echoes back.
        val labels = host.trimEnd('.').lowercase().split('.')
        if (labels.any { it.isEmpty() || it.length > 63 || it.any { c -> c.code !in 1..127 } }) return null
        val bytes = java.io.ByteArrayOutputStream(host.length + 18)
        DataOutputStream(bytes).use { out ->
            out.writeShort(queryId)
            out.writeShort(0x0100) // recursion desired
            out.writeShort(1) // one question
            out.writeShort(0)
            out.writeShort(0)
            out.writeShort(0)
            for (label in labels) {
                out.writeByte(label.length)
                out.writeBytes(label)
            }
            out.writeByte(0)
            out.writeShort(qtype)
            out.writeShort(1) // IN
        }
        return bytes.toByteArray()
    }

    /**
     * A and AAAA records of a response to our question [queryId]. Null when
     * the packet isn't such a response — another question's ID, an error
     * rcode (NXDOMAIN, REFUSED, …) or a truncated body; an empty list is a
     * valid "no such records".
     */
    internal fun parseAddresses(response: ByteArray, queryId: Int): List<InetAddress>? {
        if (response.size < 12) return null
        fun u16(at: Int) = ((response[at].toInt() and 0xFF) shl 8) or (response[at + 1].toInt() and 0xFF)
        if (u16(0) != queryId || response[3].toInt() and 0x0F != 0) return null
        val questions = u16(4)
        val answers = u16(6)
        var offset = 12
        repeat(questions) {
            // Name, then the fixed QTYPE + QCLASS.
            offset = skipName(response, offset) ?: return null
            offset += 4
            if (offset > response.size) return null
        }
        val addresses = ArrayList<InetAddress>()
        repeat(answers) {
            offset = skipName(response, offset) ?: return null
            if (offset + 10 > response.size) return null
            val recordType = u16(offset)
            val dataLen = u16(offset + 8)
            offset += 10
            if (offset + dataLen > response.size) return null
            when {
                recordType == QTYPE_A && dataLen == 4 -> addresses += InetAddress.getByAddress(response.copyOfRange(offset, offset + 4))
                recordType == QTYPE_AAAA && dataLen == 16 -> addresses += InetAddress.getByAddress(response.copyOfRange(offset, offset + 16))
            }
            offset += dataLen
        }
        return addresses
    }

    /** Offset just past the domain name at [start], following compression pointers. */
    private fun skipName(packet: ByteArray, start: Int): Int? {
        var offset = start
        var resume = -1
        repeat(MAX_NAME_STEPS) {
            if (offset >= packet.size) return null
            val length = packet[offset].toInt() and 0xFF
            when {
                length == 0 -> return if (resume >= 0) resume else offset + 1
                length >= 0xC0 -> {
                    // The name continues at the pointer's target; where the
                    // reader resumes is fixed by the first pointer alone.
                    if (resume >= 0) return resume
                    if (offset + 1 >= packet.size) return null
                    resume = offset + 2
                    offset = ((length and 0x3F) shl 8) or (packet[offset + 1].toInt() and 0xFF)
                }
                length >= 0x41 -> return null
                else -> offset += 1 + length
            }
        }
        return null
    }
}

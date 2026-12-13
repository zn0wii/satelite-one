package com.interstellar.proxy.core

import com.interstellar.proxy.data.model.ServerDns
import com.interstellar.proxy.data.model.parseDnsServerUrl
import org.junit.After
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The minimal DNS client behind [NodeDns] against loopback resolvers: the
 * TCP framing, the UDP exchange, what counts as "no answer", and the budget
 * a hinted ping hands over. Addresses are documentation ranges only.
 */
class NodeDnsTest {

    private val opened = mutableListOf<FakeResolver>()

    @After
    fun closeResolvers() {
        opened.forEach { it.close() }
    }

    private fun resolver() = FakeResolver().also { opened += it }

    private fun hint(vararg urls: String, host: String? = null) = ServerDns.of(urls.toList(), host)!!

    private fun address(name: String) = InetAddress.getByName(name)

    @Test
    fun `query carries one question in the form every resolver echoes back`() {
        val query = NodeDns.buildQuery(0x1234, "Edge.Node.", 1)!!
        // id, recursion desired, one question; the root dot is dropped
        check(query.toHex() == "1234010000010000000000000465646765046e6f64650000010001") { query.toHex() }
        // question type AAAA, class IN
        val aaaa = NodeDns.buildQuery(1, "edge.node", 28)!!
        check(aaaa.copyOfRange(aaaa.size - 4, aaaa.size).toHex() == "001c0001")
        // a name a DNS packet can't carry is refused up front, not sent
        for (name in listOf("", "a..b", ".edge.node", "a." + "x".repeat(64), "中国.example")) {
            check(NodeDns.buildQuery(1, name, 1) == null) { "'$name'" }
        }
    }

    @Test
    fun `parses the address records of a response and nothing else`() {
        // response to id 0x1234 for a.abc: a CNAME, an A whose name is a label
        // followed by a compression pointer, and an AAAA
        val response = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { out ->
                out.writeShort(0x1234)
                out.writeShort(0x8180)
                out.writeShort(1)
                out.writeShort(3)
                out.writeShort(0)
                out.writeShort(0)
                out.writeByte(1); out.writeBytes("a")
                out.writeByte(3); out.writeBytes("abc")
                out.writeByte(0)
                out.writeShort(1); out.writeShort(1)
                // CNAME a.abc → b.abc, the owner name is a pointer to offset 12
                out.writeShort(0xC00C); out.writeShort(5); out.writeShort(1); out.writeInt(60)
                val alias = byteArrayOf(1, 'b'.code.toByte(), 1, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(), 0)
                out.writeShort(alias.size); out.write(alias)
                // A b.abc: label "b", then a pointer to "abc" (offset 14)
                out.writeByte(1); out.writeBytes("b"); out.writeShort(0xC00E)
                out.writeShort(1); out.writeShort(1); out.writeInt(60)
                out.writeShort(4); out.write(byteArrayOf(192.toByte(), 0, 2, 11))
                // AAAA a.abc
                out.writeShort(0xC00C); out.writeShort(28); out.writeShort(1); out.writeInt(60)
                val v6 = ByteArray(16).also { it[15] = 1 }
                out.writeShort(16); out.write(v6)
            }
        }.toByteArray()

        check(NodeDns.parseAddresses(response, 0x1234) == listOf(address("192.0.2.11"), address("::1")))
        // not a response to our question
        check(NodeDns.parseAddresses(response, 0x1235) == null)
        // an error rcode — NXDOMAIN, REFUSED, SERVFAIL
        for (rcode in listOf(2, 3, 5)) {
            check(NodeDns.parseAddresses(response.copyOf().also { it[3] = rcode.toByte() }, 0x1234) == null) { "rcode $rcode" }
        }
        // truncated anywhere
        for (length in listOf(4, 11, 20, response.size - 1)) {
            check(NodeDns.parseAddresses(response.copyOf(length), 0x1234) == null) { "length $length" }
        }
        // a pointer that doesn't land on a label boundary is a malformed name
        val strayPointer = response.copyOf().also { it[44] = 0xC0.toByte(); it[45] = 0x0F }
        check(NodeDns.parseAddresses(strayPointer, 0x1234) == null)

        // "no such records" is a valid, empty answer
        val empty = response.copyOf().also { it[7] = 0 }
        check(NodeDns.parseAddresses(empty, 0x1234) == emptyList<InetAddress>())
    }

    @Test
    fun `resolves a node server through the subscription resolver over tcp and udp`() {
        val resolver = resolver()
        resolver.learn("edge.node", Record.a("192.0.2.11"))
        resolver.learn("v6.node", Record.aaaa("2001:db8::1"))

        val overTcp = NodeDns.resolveWithHint(hint("tcp://127.0.0.1:${resolver.port}"), "edge.node", 3_000)
        check(overTcp == listOf(address("192.0.2.11"))) { "$overTcp" }
        // A is enough; AAAA is not asked
        check(resolver.asked("tcp:edge.node/1") == 1 && resolver.asked("tcp:edge.node/28") == 0)

        // IPv6-only server: A comes back empty, so AAAA is asked
        val overUdp = NodeDns.resolveWithHint(hint("127.0.0.1:${resolver.port}"), "v6.node", 3_000)
        check(overUdp == listOf(address("2001:db8::1"))) { "$overUdp" }
        check(resolver.asked("udp:v6.node/1") == 1 && resolver.asked("udp:v6.node/28") == 1)

        // an explicit port is honored
        check(parseDnsServerUrl("tcp://127.0.0.1:${resolver.port}")!!.portOrDefault == resolver.port)
    }

    @Test
    fun `falls through to the next resolver when one has no answer or cannot be asked`() {
        val silentOnIt = resolver()
        val good = resolver()
        good.learn("edge.node", Record.a("192.0.2.11"))

        // NXDOMAIN from the first → the second answers
        val two = hint("tcp://127.0.0.1:${silentOnIt.port}", "127.0.0.1:${good.port}")
        check(NodeDns.resolveWithHint(two, "edge.node", 3_000) == listOf(address("192.0.2.11")))
        check(silentOnIt.asked("tcp:edge.node/1") == 1 && good.asked("udp:edge.node/1") == 1)

        // no DNS-over-TLS / QUIC client in this app: such a resolver is skipped
        // for the next one — and ranked first, it must not shadow it
        val tlsFirst = hint("tls://127.0.0.1:${silentOnIt.port}", "tcp://127.0.0.1:${good.port}")
        check(NodeDns.resolveWithHint(tlsFirst, "edge.node", 3_000) == listOf(address("192.0.2.11")))
        check(silentOnIt.asked("tcp:edge.node/1") == 1) { "the DoT entry was never dialed as TCP" }
        check(good.asked("tcp:edge.node/1") == 1)

        // alone it yields nothing, and so does a list where every entry is empty
        check(NodeDns.resolveWithHint(hint("quic://127.0.0.1:${good.port}"), "edge.node", 3_000) == null)
        check(NodeDns.resolveWithHint(hint("tcp://127.0.0.1:${silentOnIt.port}"), "edge.node", 3_000) == null)
    }

    @Test
    fun `a pinned address needs no lookup`() {
        val resolver = resolver().also { it.hang += "edge.node" }
        val pinned = ServerDns.of(listOf("tcp://127.0.0.1:${resolver.port}"), "192.0.2.11")!!
        check(NodeDns.resolveWithHint(pinned, "edge.node", 3_000) == listOf(address("192.0.2.11")))
        val pinnedV6 = ServerDns.of(emptyList(), "2001:db8::11")!!
        check(NodeDns.resolveWithHint(pinnedV6, "edge.node", 3_000) == listOf(address("2001:db8::11")))
        check(resolver.askedKeys().isEmpty())
    }

    @Test
    fun `answers are remembered for the next ping of the same server`() {
        val resolver = resolver()
        resolver.learn("cache.node", Record.a("192.0.2.11"))
        val dns = hint("tcp://127.0.0.1:${resolver.port}")
        repeat(3) { NodeDns.resolveWithHint(dns, "cache.node", 3_000) }
        check(resolver.asked("tcp:cache.node/1") == 1) { "one ping sweep names the same server many times" }
        // per resolver list
        NodeDns.resolveWithHint(hint("udp://127.0.0.1:${resolver.port}"), "cache.node", 3_000)
        check(resolver.asked("udp:cache.node/1") == 1)
        // per server
        NodeDns.resolveWithHint(dns, "other.node", 3_000)
        check(resolver.asked("tcp:other.node/1") == 1)
    }

    @Test
    fun `a resolver that stays silent costs no more than its budget`() {
        val resolver = resolver().also { it.hang += "slow.node" }
        val started = System.nanoTime()
        val result = NodeDns.resolveWithHint(hint("tcp://127.0.0.1:${resolver.port}"), "slow.node", 400)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        check(result == null)
        check(elapsedMs in 300..2_000) { "$elapsedMs ms for a 400 ms budget" }
    }

    @Test
    fun `a resolver named by a hostname is reached where the link says`() {
        val resolver = resolver()
        resolver.learn("edge.node", Record.a("192.0.2.11"))
        val link = object : NodeDns.Link {
            override fun resolve(name: String): List<InetAddress>? =
                if (name == "resolver.test") listOf(address("127.0.0.1")) else null
        }
        val dns = hint("tcp://resolver.test:${resolver.port}")
        check(NodeDns.resolveWithHint(dns, "edge.node", 3_000, link) == listOf(address("192.0.2.11")))
        // unknown to the link: that resolver can't be reached, nothing else to ask
        check(NodeDns.resolveWithHint(hint("tcp://unknown.test:${resolver.port}"), "edge.node", 3_000, link) == null)
    }

    @Test
    fun `doh rides the link with the resolver url and a dns-message query`() {
        val resolver = resolver()
        resolver.learn("edge.node", Record.a("192.0.2.11"))
        val asked = mutableListOf<Pair<String, ByteArray>>()
        val link = object : NodeDns.Link {
            override fun https(url: String, query: ByteArray, budgetMs: Long): ByteArray {
                asked += url to query
                // what a DoH server does: answer the DNS message it was POSTed
                return resolver.responseTo(query, "doh") ?: ByteArray(0)
            }
        }
        // the proxy suffix names an adapter of the subscription's config — dropped here too
        val dns = hint("https://pb-dns.example.com:8443/dns-query/t0ken#DIRECT")
        check(NodeDns.resolveWithHint(dns, "edge.node", 3_000, link) == listOf(address("192.0.2.11")))
        val (url, query) = asked.single()
        check(url == "https://pb-dns.example.com:8443/dns-query/t0ken")
        check(query.size > 12 && NodeDns.parseAddresses(query, -1) == null) { "a whole DNS query went on the wire" }
        check(resolver.asked("doh:edge.node/1") == 1)

        // a DoH resolver that cannot be reached yields nothing — quickly
        val closed = ServerSocket(0).use { it.localPort }
        val started = System.nanoTime()
        check(NodeDns.resolveWithHint(hint("https://127.0.0.1:$closed/dns-query"), "edge.node", 3_000) == null)
        check((System.nanoTime() - started) / 1_000_000 < 2_500)
    }

    // ---- helpers ----

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    private class Record(val type: Int, val data: ByteArray) {
        companion object {
            fun a(ip: String) = Record(1, InetAddress.getByName(ip).address)
            fun aaaa(ip: String) = Record(28, InetAddress.getByName(ip).address)
        }
    }

    /**
     * Loopback DNS resolver: answers what it was taught, over TCP and UDP on
     * one port, and remembers what it was asked. A name it wasn't taught gets
     * NXDOMAIN; a name in [hang] gets silence.
     */
    private class FakeResolver : AutoCloseable {
        private val udp = DatagramSocket(null).apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        private val tcp = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", udp.localPort), 50) }
        val port: Int get() = udp.localPort

        private val answers = ConcurrentHashMap<String, List<Record>>()
        val hang: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val asked = ConcurrentHashMap<String, AtomicInteger>()

        init {
            thread(isDaemon = true, name = "fake-dns-tcp") {
                while (!tcp.isClosed) {
                    val socket = runCatching { tcp.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        socket.use { serveTcp(it) }
                    }
                }
            }
            thread(isDaemon = true, name = "fake-dns-udp") {
                while (!udp.isClosed) {
                    val buffer = ByteArray(4096)
                    val packet = DatagramPacket(buffer, buffer.size)
                    if (!runCatching { udp.receive(packet) }.isSuccess) break
                    val response = responseTo(buffer.copyOf(packet.length), "udp") ?: continue
                    runCatching { udp.send(DatagramPacket(response, response.size, packet.socketAddress)) }
                }
            }
        }

        fun learn(name: String, vararg records: Record) {
            answers[name.lowercase()] = records.toList()
        }

        fun asked(key: String): Int = asked[key]?.get() ?: 0

        fun askedKeys(): Set<String> = asked.keys

        /** The DNS message answering [query]; null when the name is set to hang. */
        fun responseTo(query: ByteArray, transport: String): ByteArray? {
            var offset = 12
            val labels = mutableListOf<String>()
            while (query[offset].toInt() != 0) {
                val length = query[offset].toInt()
                labels += String(query, offset + 1, length, Charsets.US_ASCII)
                offset += 1 + length
            }
            val name = labels.joinToString(".").lowercase()
            val qtype = u16(query, offset + 1)
            asked.getOrPut("$transport:$name/$qtype") { AtomicInteger() }.incrementAndGet()
            if (name in hang) return null
            val records = answers[name]?.filter { it.type == qtype }.orEmpty()
            val rcode = if (answers.containsKey(name)) 0 else 3
            return ByteArrayOutputStream().apply {
                DataOutputStream(this).use { out ->
                    out.writeShort(u16(query, 0))
                    out.writeShort(0x8180 or rcode)
                    out.writeShort(1)
                    out.writeShort(records.size)
                    out.writeShort(0)
                    out.writeShort(0)
                    // the question, echoed
                    out.write(query, 12, query.size - 12)
                    for (record in records) {
                        out.writeShort(0xC00C)
                        out.writeShort(record.type)
                        out.writeShort(1)
                        out.writeInt(60)
                        out.writeShort(record.data.size)
                        out.write(record.data)
                    }
                }
            }.toByteArray()
        }

        private fun serveTcp(socket: Socket) {
            socket.soTimeout = 15_000
            val input: InputStream = socket.getInputStream()
            val output = socket.getOutputStream()
            while (true) {
                val high = input.read()
                val low = input.read()
                if (high < 0 || low < 0) return
                val length = high shl 8 or low
                val query = ByteArray(length)
                var read = 0
                while (read < length) {
                    val count = input.read(query, read, length - read)
                    if (count < 0) return
                    read += count
                }
                val response = responseTo(query, "tcp") ?: continue
                output.write(response.size shr 8)
                output.write(response.size)
                output.write(response)
                output.flush()
            }
        }

        private fun u16(bytes: ByteArray, at: Int) = ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)

        override fun close() {
            runCatching { tcp.close() }
            runCatching { udp.close() }
        }
    }
}

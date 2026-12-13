package com.interstellar.proxy.core

import com.interstellar.proxy.data.config.ProbeLane
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread

/**
 * Unified delay against a loopback stand-in for the core's probe lane. The
 * number users compare nodes by must be the warm request alone — the first
 * request's dial and handshakes are what made the old numbers several times
 * the steady-state latency — and a dead node must never read as instant.
 *
 * The stand-in behaves as measured on sing-box 1.13: a CONNECT with the
 * lane's account is confirmed (200) before the core dials, and that one
 * tunnel carries every request after it; a refused account is answered 407
 * and the connection reset right behind it; a node the core cannot dial is
 * a tunnel dropped under the first request.
 */
class UnifiedDelayTest {

    /**
     * Stands in for the lane: a loopback HTTP proxy that takes the account
     * from the CONNECT's `Proxy-Authorization`, and answers each account the
     * way the test staged it. On port 443 it is also the test site, speaking
     * TLS with a certificate of its own. Records what each connection
     * carried, so a measurement can be checked for reuse.
     */
    private class FakeLane : AutoCloseable {
        private val server = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0), 50) }
        val lane = ProbeLane(server.localPort, SECRET)
        private val siteTls by lazy { siteContext() }

        /** ms before the first HEAD of a tunnel is answered — the dial and handshakes. */
        val firstDelay = ConcurrentHashMap<String, Long>()

        /** ms before a later HEAD of a tunnel is answered. */
        val warmDelay = ConcurrentHashMap<String, Long>()

        /** Accounts the lane answers to CONNECT with this status instead of a tunnel. */
        val connectStatus = ConcurrentHashMap<String, Int>()

        /** Accounts whose 407 is followed by a reset — sing-box's way of refusing one. */
        val resetBehind407: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Accounts whose connection is dropped at CONNECT without any answer. */
        val resetBeforeAnswer: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Accounts whose CONNECT is never answered. */
        val silent: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Accounts whose confirmed tunnel is dropped under the first HEAD — a node the core cannot dial. */
        val dropHead: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** What each connection carried, in order: `CONNECT <account>`, `HEAD <account>` … */
        val connections: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())

        /** `host:port` of every CONNECT, as the client named the target. */
        val authorities = Collections.synchronizedList(mutableListOf<String>())
        val requestLines = Collections.synchronizedList(mutableListOf<String>())
        val hostHeaders = Collections.synchronizedList(mutableListOf<String>())
        val passwords = Collections.synchronizedList(mutableListOf<String>())

        init {
            thread(isDaemon = true, name = "fake-lane") {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    // the client may hang up mid-exchange (a timed-out warm request)
                    thread(isDaemon = true) { socket.use { runCatching { serve(it) } } }
                }
            }
        }

        private fun serve(socket: Socket) {
            socket.soTimeout = 15_000
            var input: InputStream = socket.getInputStream()
            var output: OutputStream = socket.getOutputStream()
            val carried = mutableListOf<String>()
            connections += carried
            var account: String? = null
            var heads = 0
            while (true) {
                val head = readHead(input) ?: return
                val requestLine = head.lineSequence().first()
                if (requestLine.startsWith("CONNECT ")) {
                    // no login or the wrong password — the lane answers 407, like the core
                    val credential = AUTHORIZATION.find(head)?.groupValues?.get(1)?.let(::credentialOf)
                        ?: return respond(output, 407)
                    val (name, password) = credential
                    passwords += password
                    carried += "CONNECT $name"
                    authorities += requestLine.split(' ')[1]
                    if (password != lane.secret) return respond(output, 407)
                    if (name in resetBeforeAnswer) {
                        // an RST: close with unsent data pending
                        socket.setSoLinger(true, 0)
                        return
                    }
                    connectStatus[name]?.let { return respond(output, it) }
                    account = name
                    if (name in resetBehind407) {
                        respond(output, 407)
                        socket.setSoLinger(true, 0)
                        return
                    }
                    if (name in silent) {
                        Thread.sleep(15_000)
                        return
                    }
                    // the client only speaks once the tunnel is confirmed
                    respond(output, 200)
                    // the site behind the tunnel speaks TLS on 443
                    if (authorities.last().endsWith(":443")) {
                        val ssl = siteTls.socketFactory.createSocket(socket, "probe.test", 443, true) as SSLSocket
                        ssl.useClientMode = false
                        ssl.startHandshake()
                        input = ssl.inputStream
                        output = ssl.outputStream
                    }
                } else {
                    val name = account ?: return respond(output, 407)
                    carried += "HEAD $name"
                    requestLines += requestLine
                    hostHeaders += HOST_HEADER.find(head)?.groupValues?.get(1) ?: ""
                    if (name in dropHead) return
                    heads++
                    if (heads == 1) firstDelay[name]?.let { Thread.sleep(it) } else warmDelay[name]?.let { Thread.sleep(it) }
                    respond(output, 204)
                }
            }
        }

        /** Account and password of a Basic credential, decoded as UTF-8. */
        private fun credentialOf(value: String): Pair<String, String>? {
            if (!value.substringBefore(' ').equals("Basic", ignoreCase = true)) return null
            val decoded = runCatching {
                String(Base64.getDecoder().decode(value.substringAfter(' ')), Charsets.UTF_8)
            }.getOrNull() ?: return null
            return decoded.substringBefore(':') to decoded.substringAfter(':')
        }

        private fun readHead(input: InputStream): String? {
            val head = ByteArrayOutputStream()
            var tail = 0
            while (true) {
                val byte = input.read()
                if (byte < 0) return if (head.size() == 0) null else String(head.toByteArray(), Charsets.ISO_8859_1)
                head.write(byte)
                tail = tail shl 8 or byte
                if (tail == 0x0D0A0D0A) return String(head.toByteArray(), Charsets.ISO_8859_1)
            }
        }

        private fun respond(output: OutputStream, code: Int) {
            val reason = when (code) {
                200 -> "Connection Established"
                204 -> "No Content"
                407 -> "Proxy Authentication Required"
                502 -> "Bad Gateway"
                else -> "Status $code"
            }
            val head = buildString {
                append("HTTP/1.1 $code $reason\r\n")
                if (code == 407) append("Proxy-Authenticate: Basic realm=\"probe\"\r\n")
                append("Content-Length: 0\r\n\r\n")
            }
            output.write(head.toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }

        override fun close() {
            runCatching { server.close() }
        }
    }

    private fun millis(outcome: UnifiedDelay.Outcome): Int =
        (outcome as? UnifiedDelay.Outcome.Measured)?.millis ?: error("$outcome")

    /** The test site over TLS — the production path. */
    private val site = "https://probe.test/generate_204"

    /** The same without the handshake: for the tests that measure time. */
    private val plain = "http://probe.test/generate_204"

    @Test
    fun `times the warm request on the connection the first one opened`() {
        FakeLane().use { fake ->
            fake.firstDelay["warm"] = 500
            val outcome = UnifiedDelay.measure(fake.lane, "warm", plain, 5_000)
            // the first request's 500 ms of dialing and handshakes are left out of the number
            check(millis(outcome) < 400) { "${millis(outcome)} ms" }
            // one tunnel carried the login and both requests
            check(fake.connections.toList() == listOf(listOf("CONNECT warm", "HEAD warm", "HEAD warm"))) { "${fake.connections}" }
        }
    }

    @Test
    fun `rides a connect tunnel and names the target the way the url does`() {
        FakeLane().use { fake ->
            UnifiedDelay.measure(fake.lane, "a", "http://probe.test:8080/a/b?x=1", 5_000)
            UnifiedDelay.measure(fake.lane, "a", site, 5_000, tls = trustingClient())
            check(fake.authorities.toList() == listOf("probe.test:8080", "probe.test:443")) { "${fake.authorities}" }
            // the port goes into Host only where it is not the scheme's default
            check(fake.hostHeaders.toList() == listOf("probe.test:8080", "probe.test:8080", "probe.test", "probe.test")) { "${fake.hostHeaders}" }
            check(fake.requestLines.toList() == listOf(
                "HEAD /a/b?x=1 HTTP/1.1", "HEAD /a/b?x=1 HTTP/1.1", "HEAD /generate_204 HTTP/1.1", "HEAD /generate_204 HTTP/1.1",
            )) { "${fake.requestLines}" }
            // each measurement was one connection end to end
            check(fake.connections.map { it.size }.toList() == listOf(3, 3)) { "${fake.connections}" }
        }
    }

    @Test
    fun `tls with the test site is verified like any client would`() {
        FakeLane().use { fake ->
            // the site's certificate is in no trust store of the system
            val stranger = UnifiedDelay.measure(fake.lane, "a", site, 5_000)
            check(stranger is UnifiedDelay.Outcome.NodeFailed) { "$stranger" }
            // trusted — but issued for another name
            val wrongName = UnifiedDelay.measure(fake.lane, "a", "https://other.test/generate_204", 5_000, trustingClient())
            check(wrongName is UnifiedDelay.Outcome.NodeFailed) { "$wrongName" }
            check(fake.connections.size == 2 && fake.connections.all { it.size == 1 }) {
                "no request went down an unverified tunnel: ${fake.connections}"
            }
            // the handshake is the first request's to pay
            fake.firstDelay["a"] = 500
            val warm = UnifiedDelay.measure(fake.lane, "a", site, 5_000, tls = trustingClient())
            check(millis(warm) < 400) { "${millis(warm)} ms" }
            check(fake.connections.last() == listOf("CONNECT a", "HEAD a", "HEAD a"))
        }
    }

    @Test
    fun `sends the account as the proxy login, utf-8 tags included`() {
        FakeLane().use { fake ->
            val tag = "🇭🇰 香港 01 · 测试"
            UnifiedDelay.measure(fake.lane, tag, plain, 5_000)
            check(fake.connections.toList() == listOf(listOf("CONNECT $tag", "HEAD $tag", "HEAD $tag"))) { "${fake.connections}" }
            check(fake.passwords.toList() == listOf(SECRET)) { "the lane's password, ${fake.passwords}" }
        }
    }

    @Test
    fun `a refused account is not a node failure`() {
        FakeLane().use { fake ->
            // a stale secret: the lane of a config the core no longer runs
            val outcome = UnifiedDelay.measure(fake.lane.copy(secret = "stale"), "node", plain, 5_000)
            check(outcome is UnifiedDelay.Outcome.LaneUnavailable) { "$outcome" }
            check(fake.connections.toList() == listOf(listOf("CONNECT node"))) { "nothing is sent down a refused tunnel" }
        }
    }

    @Test
    fun `a node the lane cannot dial is a node failure, never an instant one`() {
        FakeLane().use { fake ->
            // the core's own way: the tunnel is confirmed before it dials, and
            // dropped under the first request when the dial fails
            fake.dropHead += "dead"
            val dropped = UnifiedDelay.measure(fake.lane, "dead", plain, 5_000)
            check(dropped is UnifiedDelay.Outcome.NodeFailed) { "$dropped" }
            check(fake.connections.toList() == listOf(listOf("CONNECT dead", "HEAD dead"))) { "${fake.connections}" }
            // a lane that answers a status instead
            for (code in listOf(400, 403, 500, 502, 504)) {
                fake.connectStatus["dead"] = code
                val outcome = UnifiedDelay.measure(fake.lane, "dead", plain, 5_000)
                check(outcome is UnifiedDelay.Outcome.NodeFailed) { "$code: $outcome" }
            }
            // nothing was retried inside a failed tunnel — a retry would be timed and read ~0 ms
            check(fake.connections.drop(1).map { it.size }.toList() == List(5) { 1 }) { "${fake.connections}" }
        }
    }

    @Test
    fun `a lane that ends the connection before confirming the tunnel is unavailable`() {
        FakeLane().use { fake ->
            // sing-box resets right behind its 407: whether that answer is
            // read or lost to the reset, the lane is of no use — not the node
            fake.resetBehind407 += "node"
            repeat(5) {
                val outcome = UnifiedDelay.measure(fake.lane, "node", plain, 5_000)
                check(outcome is UnifiedDelay.Outcome.LaneUnavailable) { "$outcome" }
            }
            check(fake.connections.map { it.size }.toList() == List(5) { 1 }) { "${fake.connections}" }

            // a lane that drops the connection without any answer
            fake.resetBeforeAnswer += "other"
            val dropped = UnifiedDelay.measure(fake.lane, "other", plain, 700)
            check(dropped is UnifiedDelay.Outcome.LaneUnavailable) { "$dropped" }

            // or never answers at all: the budget is spent, and it is still not the node's doing
            fake.silent += "quiet"
            val started = System.nanoTime()
            val silent = UnifiedDelay.measure(fake.lane, "quiet", plain, 700)
            check(silent is UnifiedDelay.Outcome.LaneUnavailable) { "$silent" }
            check((System.nanoTime() - started) / 1_000_000 in 500..2_500) { "one budget for the wait" }
        }
    }

    @Test
    fun `a lane nobody listens on is unavailable, not a dead node`() {
        // the core is down or regenerating: its port is not picked up yet
        val closed = ServerSocket(0).use { it.localPort }
        val outcome = UnifiedDelay.measure(ProbeLane(closed, SECRET), "node", site, 15_000)
        check(outcome is UnifiedDelay.Outcome.LaneUnavailable) { "$outcome" }
    }

    @Test
    fun `both requests share one budget`() {
        FakeLane().use { fake ->
            fake.firstDelay["slow"] = 600
            fake.warmDelay["slow"] = 5_000
            val started = System.nanoTime()
            val measured = millis(UnifiedDelay.measure(fake.lane, "slow", plain, 1_500))
            val elapsed = (System.nanoTime() - started) / 1_000_000
            // the warm request got only what was left and was cut off: the
            // time since the first request started is reported instead
            check(measured in 500..1_600 && elapsed in 600..2_600) { "measured=$measured elapsed=$elapsed" }
            check(fake.connections.single().size == 3)
        }
    }

    @Test
    fun `each node is measured on a connection of its own`() {
        FakeLane().use { fake ->
            UnifiedDelay.measure(fake.lane, "a", plain, 5_000)
            UnifiedDelay.measure(fake.lane, "b", plain, 5_000)
            // a connection of another account's would leave through that node
            check(fake.connections.toList() == listOf(listOf("CONNECT a", "HEAD a", "HEAD a"), listOf("CONNECT b", "HEAD b", "HEAD b"))) {
                "${fake.connections}"
            }
        }
    }

    @Test
    fun `a url that names no site fails the probe`() {
        FakeLane().use { fake ->
            for (url in listOf("ftp://probe.test/x", "probe.test", "https://", "https:///x")) {
                check(UnifiedDelay.measure(fake.lane, "a", url, 5_000) is UnifiedDelay.Outcome.NodeFailed) { url }
            }
            check(fake.connections.isEmpty())
        }
    }

    @Test
    fun `mihomo unified delay is read off the top-level key`() {
        for (config in listOf("unified-delay: true\n", "unified-delay: True  # clash clients' number\r\n", "unified-delay: 'yes'\n")) {
            check(UnifiedDelay.mihomoReportsUnifiedDelay(config)) { config }
        }
        for (config in listOf(null, "", "unified-delay: false\n", "# unified-delay: true\n", "tun:\n  unified-delay: true\n")) {
            check(!UnifiedDelay.mihomoReportsUnifiedDelay(config)) { "$config" }
        }
    }

    private companion object {
        const val SECRET = "0123456789abcdef0123456789abcdef"

        val AUTHORIZATION = Regex("(?im)^Proxy-Authorization:[ \\t]*(.+?)[ \\t]*\\r?$")
        val HOST_HEADER = Regex("(?im)^Host:[ \\t]*(.+?)[ \\t]*\\r?$")

        /**
         * The test site's key and self-signed certificate (name `probe.test`,
         * a reserved TLD) — generated once with keytool for these tests and
         * valid for a hundred years.
         */
        private val SITE_KEY = "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQCS2nUWqEDLij3Y0WpE/cjAgxKGizcsX9foYdXLgfp6ES1feFty" +
            "8C25i6dwPy2uMiIJPh3pczA6ffZewhbUe3SRyRfT3IRFL4E4nGCgaqOyutn2J9GNzr9r/sW0JC2ojhF/ZeYR3y7uz2uWMyilrEfw" +
            "t1RfJoRK+dqy+cWngGu6mlGbpNToTwwGTqHvCLCjcOX0CpU84SsGN6Sf8N005yg0Ap+9qpYh0YlCJ4c7khjZ37VPLBrfVLaaCBnz" +
            "6C+8trshx1OUrSmB6rUjwjjmCzSre9I6BSvGgUjXAiuJ6OCcxBuIolzMfFwWHW7i3A4bpNv6n+2JS2vqsKTlyQ0g7Fw9AgMBAAEC" +
            "ggEABj32PM35YG1yLuAf4JTaTqHY92e9eEu5Sq216l44/lfykhyfOSXPsROoPKjYJo+yS1Wc7IpdN29D5J04CTTCLLGGgMEzzMO1" +
            "02kvi5dczpZgo1+SlFuAXspyhDNcJCOochOBEatnPEwMFP38W/u/BxKpKcONBf7UIUgP8wxjXTLCNJBwU13gOhOeSpixGRq9htmR" +
            "tjO89ARmZlPUIvdnNI7BVvr3RAvXMuPzvZnjWHNFkIbfdVpuFT7BKmfAhxrmAjmO5bOzq9wYuke7TAzY6i4aAOjhLU0E61BF2sFY" +
            "A5KMM/fgIyU98FBK4bKXiThWCebg+3a9Dgx+zsBtvKx/AQKBgQDEWHOj5bS7/Pp6x8xmD819586qwxu+3nr7MuySbfX6QFYHv6wz" +
            "1WtL5jDqqSMv5qhkGBCkNNw4tAIXzuw3ckZodnSf64Jkdi/5z5Y51Ni3jLut6DoUnzyLm9PJcYpqAPAdydXujQqSo50kKuonPsj/" +
            "qGFOjCdduwC8gVu6daF5fQKBgQC/eI6SKlC1UEIjNmaAQ7N2HYhqiuo6pObOHlxhbwl8f5wAA/g8GRRN9Na51kIZSdnLF4PctttN" +
            "7S0HF6LF0hqSGU4A9GCWldBN/uDFGVUTnhcnQl1ybFPxjWnD34bMLKPTfFFWadYaLOmPPtb8DCMmhe4Y9/V56VV2M0z1z6HpwQKB" +
            "gBkzsUQsS9KFWjFATAAdryamBmTsvjb1n5t2od75tkT01RYRiCzvC+KmHUlBhH61gI+4dwpcrpeoo0wjBzbmuBrYeYe9VvNGKEpM" +
            "Vt/9bgPBUKW11R6ogcD5s2l75WRN0oRAT/FasSy5S4ZE6+E1sd7+4d6PJs5lHmcTw45fYuaRAoGAR6kHMw1DR5jSJ/ukQT0VXY+Q" +
            "DtAO+gPdnicezBiSpFXePOM/dL6uKr8H3mWiN3S8XpZec6y8R14NDCp8cS1BZIyz9QeBXtqTK53I4fupK75vS/I6pyiEAlO60eRG" +
            "vwO2DODqUD0sNH+6qjIKpCqmvTRC+HVVGluJ8MMiep1LLAECgYEAqM84aHLIwXavdA5LAD3wUsoDh1F0Q/9q2JvCG8owKUpDz76V" +
            "LJDGppiszRBl46OrxiXi7qcKH4XNePgI/oUU9BEPsh80lmW2jxgGfpRpoeQ6/jsgGjZ1vvoFSITH/8h3xjL66RlH/Y83xkpAH3vf" +
            "dGUx+SiHrRq1U++TgLNEO7o="
        private val SITE_CERT = "MIIC5jCCAc6gAwIBAgIITDcvlxDH5uMwDQYJKoZIhvcNAQEMBQAwFTETMBEGA1UEAxMKcHJvYmUudGVzdDAgFw0xOTEyMzExNjAw" +
            "MDBaGA8yMTE5MTIwNzE2MDAwMFowFTETMBEGA1UEAxMKcHJvYmUudGVzdDCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEB" +
            "AJLadRaoQMuKPdjRakT9yMCDEoaLNyxf1+hh1cuB+noRLV94W3LwLbmLp3A/La4yIgk+HelzMDp99l7CFtR7dJHJF9PchEUvgTic" +
            "YKBqo7K62fYn0Y3Ov2v+xbQkLaiOEX9l5hHfLu7Pa5YzKKWsR/C3VF8mhEr52rL5xaeAa7qaUZuk1OhPDAZOoe8IsKNw5fQKlTzh" +
            "KwY3pJ/w3TTnKDQCn72qliHRiUInhzuSGNnftU8sGt9UtpoIGfPoL7y2uyHHU5StKYHqtSPCOOYLNKt70joFK8aBSNcCK4no4JzE" +
            "G4iiXMx8XBYdbuLcDhuk2/qf7YlLa+qwpOXJDSDsXD0CAwEAAaM4MDYwHQYDVR0OBBYEFJisj7SbNk/qeFn2ZQJIAiT1onz0MBUG" +
            "A1UdEQQOMAyCCnByb2JlLnRlc3QwDQYJKoZIhvcNAQEMBQADggEBAB/p6c5+EDfqzLXEQShuyMXpu3DE8BEQFh68REMuyY9yIxw/" +
            "M6jnLDKG9saLOILemlyDg4SK7llfapdIxs3U9KwgNvw0hTVTAscH4nHm9icC7sIoqHtbwSU8AKJk3MFu2bglDkSwW1vXqLPO49dm" +
            "bLZ6vYJXPsCD8aktZ860Vguy3P4OqLm76+FOQLG8FvpEMD4TolN6F9wEZ7Kf2EHlCVt6VBCjGKEG0Qdh3yfze/KSlTkR7SmLvI+y" +
            "ry2d45dOC6QuvHqkMe1dET3eglzpSIufIkiyKeVz1W0Ybo3jZvvheQAUYtoL9bJtc31PI9jtrXJ9XjG7OzHPVjyYXMDJBHQ="

        fun siteCertificate(): X509Certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(Base64.getDecoder().decode(SITE_CERT))) as X509Certificate

        private fun siteKey(): PrivateKey =
            KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(SITE_KEY)))

        private fun emptyStore() = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }

        /** The stand-in as the test site: presents the site's certificate. */
        fun siteContext(): SSLContext {
            val keys = emptyStore().apply { setKeyEntry("probe", siteKey(), CharArray(0), arrayOf(siteCertificate())) }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, CharArray(0)) }
            return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        }

        /** A client that trusts the test site — and nothing else. */
        fun trustingClient(): SSLSocketFactory {
            val trusted = emptyStore().apply { setCertificateEntry("probe", siteCertificate()) }
            val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }
            return SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, null) }.socketFactory
        }
    }
}

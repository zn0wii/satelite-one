package com.interstellar.proxy.core

import com.interstellar.proxy.data.config.ProbeLane
import okhttp3.Credentials
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Unified delay — the number Clash clients show for a node.
 *
 * A URL test that times its only request also times everything that happens
 * once per connection: dialing the node, the handshake with it, the TLS
 * handshake with the test site. That leaves the number several times the
 * steady-state request latency, and noisy on top of it. Clash clients
 * (FlClash by default) report the second of two requests sent over one
 * connection instead — mihomo's `unified-delay`.
 *
 * mihomo computes it inside its delay API (the generated config sets
 * `unified-delay: true`). sing-box's API has no such mode (every call is a
 * fresh connection), so for a sing-box core the app measures it itself,
 * through the config's probe lane ([ProbeLane]): every account of that lane
 * leaves through one node.
 */
object UnifiedDelay {
    /** How latency tests get a unified number out of the running core. */
    sealed interface Mode {
        /** The core's delay API already returns one (mihomo started with `unified-delay`): a single call is enough. */
        data object Core : Mode

        /** The core's delay API always times a cold request (sing-box): the app measures through this lane instead. */
        data class Lane(val lane: ProbeLane) : Mode

        /** A profile of unknown footing (raw / custom): two URL tests, the second preferred. */
        data object TwoCall : Mode
    }

    sealed interface Outcome {
        /** Latency in ms of the warm request through the node. */
        data class Measured(val millis: Int) : Outcome

        /**
         * The running core offers no usable lane (config regenerated ahead of
         * its reload, core down, refused the account) — the caller falls back
         * to the kernel's delay API.
         */
        data class LaneUnavailable(val reason: String) : Outcome

        /** The lane answered, but the node could not carry the request. */
        data class NodeFailed(val reason: String) : Outcome
    }

    /**
     * What mihomo and sing-box speak for a URL test — the URL the generated
     * urltest groups and mihomo's own groups probe with.
     */
    const val TEST_URL = "https://www.gstatic.com/generate_204"

    /** A response head longer than this is not an answer to a HEAD. */
    private const val MAX_HEAD_BYTES = 16 * 1024

    /**
     * Latency in ms of a warm request through the node behind [tag].
     *
     * Mirrors mihomo's `URLTest` under `unified-delay`: the first request
     * establishes the connection and is only checked for failure; the second,
     * sent over that same connection, is what gets timed. Both share the one
     * [timeoutMs]. A second request that fails is ignored and the time since
     * the first one started is reported instead — as mihomo does.
     *
     * The requests ride a CONNECT tunnel through the lane, on one socket this
     * function owns — written by hand for that reason. A plain-HTTP request
     * would not do: the core's HTTP inbound parses each one and opens an
     * outbound connection of its own for it, so the second request would pay
     * the dial and the handshakes all over again. And OkHttp would blur the
     * outcome classes: it reports a refused account (407) and every other
     * failed CONNECT as the same exception, and silently retries a request
     * on a fresh connection when the pooled one was dropped.
     *
     * Where the line between the two failure classes falls follows what
     * sing-box does: a refused account is answered 407, and the lane confirms
     * the tunnel (200) before it even starts dialing — so everything that
     * goes wrong after that confirmation is the node's, and a connection that
     * ends before it never got past the lane.
     */
    fun measure(
        lane: ProbeLane,
        tag: String,
        url: String,
        timeoutMs: Long,
        tls: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
    ): Outcome {
        val target = Target.parse(url) ?: return Outcome.NodeFailed("bad probe url: $url")
        val started = System.nanoTime()
        val socket = Socket()
        // the TLS socket inside the tunnel closes the socket it wraps: track whichever is on top
        var open: Socket = socket
        try {
            // The lane itself: only a connection that never came up fails here.
            val toLane = try {
                socket.soTimeout = timeoutMs.toInt()
                socket.connect(InetSocketAddress("127.0.0.1", lane.port), timeoutMs.toInt())
                Exchange(socket)
            } catch (e: IOException) {
                return Outcome.LaneUnavailable("lane unreachable: ${e.message}")
            }

            // The tunnel: the lane's account is the proxy's login, UTF-8 — node
            // tags carry emoji and CJK.
            val connect = try {
                socket.soTimeout = remainingMs(started, timeoutMs)
                toLane.output.write(
                    (
                        "CONNECT ${target.authority} HTTP/1.1\r\n" +
                            "Host: ${target.authority}\r\n" +
                            "Proxy-Authorization: ${Credentials.basic(tag, lane.secret, Charsets.UTF_8)}\r\n" +
                            "\r\n"
                        ).toByteArray(Charsets.ISO_8859_1),
                )
                toLane.output.flush()
                readStatus(toLane.input)
            } catch (e: IOException) {
                // sing-box answers a refused account 407 and resets right
                // behind it: the answer may be lost to the reset. A lane that
                // dies here is no more use than one that refused.
                return Outcome.LaneUnavailable("lane did not confirm the tunnel: ${e.message}")
            }
            when {
                connect == null -> return Outcome.LaneUnavailable("lane closed the connection before confirming the tunnel")
                connect == 407 -> return Outcome.LaneUnavailable("lane refused the account (407)")
                connect !in 200..299 -> return Outcome.NodeFailed("lane answered HTTP $connect to CONNECT")
            }

            // With the tunnel confirmed the lane has accepted the account:
            // from here on every failure is the node's.
            val exchange = if (target.tls) handshake(socket, target, tls, started, timeoutMs).also { open = it.socket } else toLane

            val first = head(exchange, target, started, timeoutMs)
            if (first == null || first >= 400) {
                return Outcome.NodeFailed("probe failed: ${first?.let { "HTTP $it" } ?: "connection dropped"}")
            }

            val second = System.nanoTime()
            // One budget for both requests: the warm one gets what is left of it.
            val warm = runCatching { head(exchange, target, started, timeoutMs)?.let { it < 400 } == true }.getOrDefault(false)
            return Outcome.Measured(if (warm) millisSince(second) else millisSince(started))
        } catch (e: IOException) {
            return Outcome.NodeFailed("probe failed: ${e.message}")
        } finally {
            runCatching { open.close() }
        }
    }

    /** TLS with the test site, inside the tunnel — the handshake is the first request's to pay. */
    private fun handshake(socket: Socket, target: Target, factory: SSLSocketFactory, started: Long, timeoutMs: Long): Exchange {
        val ssl = factory.createSocket(socket, target.host, target.port, true) as? SSLSocket
            ?: throw IOException("no TLS socket for ${target.host}")
        // verified like any client would: the chain and the name
        ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        ssl.soTimeout = remainingMs(started, timeoutMs)
        ssl.startHandshake()
        return Exchange(ssl)
    }

    /** One HEAD; its status, or null when the peer closed the stream. */
    private fun head(exchange: Exchange, target: Target, started: Long, timeoutMs: Long): Int? {
        exchange.socket.soTimeout = remainingMs(started, timeoutMs)
        exchange.output.write(
            ("HEAD ${target.path} HTTP/1.1\r\nHost: ${target.hostHeader}\r\nConnection: keep-alive\r\n\r\n")
                .toByteArray(Charsets.ISO_8859_1),
        )
        exchange.output.flush()
        return readStatus(exchange.input)
    }

    /** Status code of one response head (a HEAD answers with none of the body); null when the stream ended first. */
    private fun readStatus(input: InputStream): Int? {
        val status = readLine(input) ?: return null
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("not a status line: $status")
        repeat(256) {
            when (readLine(input) ?: return null) {
                "" -> return code
            }
        }
        throw IOException("oversized response head")
    }

    private fun readLine(input: InputStream): String? {
        val line = ByteArrayOutputStream(80)
        while (true) {
            val byte = input.read()
            if (byte < 0) return if (line.size() == 0) null else line.toString("ISO-8859-1")
            if (byte == '\n'.code) return line.toString("ISO-8859-1").removeSuffix("\r")
            if (line.size() >= MAX_HEAD_BYTES) throw IOException("oversized response head")
            line.write(byte)
        }
    }

    private fun remainingMs(started: Long, timeoutMs: Long): Int = (timeoutMs - millisSince(started)).toInt().coerceAtLeast(1)

    private fun millisSince(nanos: Long): Int = ((System.nanoTime() - nanos) / 1_000_000).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

    /**
     * One socket's streams. The input is buffered and kept for the socket's
     * whole life: a response head read straight off the socket costs a
     * syscall per byte — which would land in the timed number — and bytes
     * read ahead must not be lost between the two requests.
     */
    private class Exchange(val socket: Socket) {
        val input: InputStream = BufferedInputStream(socket.getInputStream(), 4 * 1024)
        val output: OutputStream = socket.getOutputStream()
    }

    /** The test site, as the lane and the request line name it. */
    private class Target(val host: String, val port: Int, val tls: Boolean, val path: String) {
        /** `host:port` for CONNECT — IPv6 in brackets. */
        val authority: String get() = "${if (host.contains(':')) "[$host]" else host}:$port"

        /** `Host` header: the port only where it is not the scheme's default. */
        val hostHeader: String
            get() {
                val name = if (host.contains(':')) "[$host]" else host
                return if ((tls && port == 443) || (!tls && port == 80)) name else "$name:$port"
            }

        companion object {
            fun parse(url: String): Target? = runCatching {
                val uri = URI(url)
                val tls = uri.scheme.equals("https", ignoreCase = true)
                if (!tls && !uri.scheme.equals("http", ignoreCase = true)) return null
                val host = uri.host ?: return null
                val port = if (uri.port > 0) uri.port else if (tls) 443 else 80
                val path = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
                Target(host, port, tls, path)
            }.getOrNull()
        }
    }

    /**
     * Whether a mihomo config already reports unified delay — a top-level
     * `unified-delay: true`. Line-scanned: raw airport configs can be large
     * and this runs once per test run.
     */
    fun mihomoReportsUnifiedDelay(config: String?): Boolean {
        if (config.isNullOrBlank()) return false
        val line = Regex("""^unified-delay:\s*["']?(true|yes)["']?\s*(#.*)?$""", RegexOption.IGNORE_CASE)
        // matched unindented: a top-level key sits at column 0
        return config.lineSequence().any { line.matches(it.trimEnd()) }
    }
}

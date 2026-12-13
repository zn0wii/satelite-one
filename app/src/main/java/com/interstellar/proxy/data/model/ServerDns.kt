package com.interstellar.proxy.data.model

import kotlinx.serialization.Serializable

/**
 * Subscription-declared resolvers for proxy **server** addresses —
 * the Kotlin counterpart of satelite-proxy's domain/server_dns.rs.
 *
 * Some airports hand out node hostnames public DNS cannot answer — private
 * domains served only by the airport's own DNS. The Clash document declares
 * how to resolve them in `dns.proxy-server-nameserver` (optionally narrowed
 * per domain by `proxy-server-nameserver-policy`), or pins them outright in
 * the top-level `hosts` map. Every Clash client that keeps the document's
 * DNS section resolves them natively; the app used to read only `proxies:`,
 * so each such node died at dial time — which the UI shows as "timeout" on
 * every latency test. [com.interstellar.proxy.data.subscription.ServerDnsDoc]
 * folds the declarations into a [ServerDns] per node ([ProxyNode.serverDns])
 * and the three generators wire it into their core.
 */

/** Wire transport of one DNS resolver. */
enum class DnsTransport(val wire: String) {
    UDP("udp"),
    TCP("tcp"),
    TLS("tls"),
    QUIC("quic"),
    HTTPS("https"),
}

/** One parsed DNS resolver URL (mihomo nameserver grammar). */
data class DnsServerSpec(
    val transport: DnsTransport,
    /** IPv4 address, bare IPv6 address or DNS name — never bracketed. */
    val host: String,
    /** Explicit port; null leaves the transport default. */
    val port: Int?,
    /** Request path incl. query, with a leading `/` (HTTP transports only). */
    val path: String? = null,
) {
    /** Port on the wire — explicit or the transport default (53 plain DNS, 853 DoT / DoQ, 443 DoH). */
    val portOrDefault: Int
        get() = port ?: when (transport) {
            DnsTransport.UDP, DnsTransport.TCP -> 53
            DnsTransport.TLS, DnsTransport.QUIC -> 853
            DnsTransport.HTTPS -> 443
        }

    val hostIsIp: Boolean
        get() = isIpLiteral(host)

    /** Transport-independent identity of this resolver (tag / dedup input). */
    fun key(): String = "${transport.wire}|$host|$portOrDefault|${path.orEmpty()}"

    /** `scheme://host[:port][/path]` — IPv6 hosts bracketed. */
    val url: String
        get() {
            val name = if (host.contains(':')) "[$host]" else host
            return "${transport.wire}://$name${port?.let { ":$it" }.orEmpty()}${path.orEmpty()}"
        }
}

/** How the source subscription says to resolve one node's server address. */
@Serializable
data class ServerDns(
    /**
     * Resolver URLs (mihomo nameserver grammar, `#proxy` suffix stripped) in
     * subscription order: the document's `proxy-server-nameserver` list, or
     * its `proxy-server-nameserver-policy` entry when the server matches one.
     * Entries that don't parse as a DNS server URL are dropped at parse
     * time, so nothing here can break a core config.
     */
    val nameservers: List<String> = emptyList(),
    /** Static address for the server — a top-level `hosts` row naming it. */
    val host: String? = null,
) {
    val isEmpty: Boolean
        get() = host == null && nameservers.isEmpty()

    /** Parsed resolvers in subscription order. */
    fun specs(): List<DnsServerSpec> = nameservers.mapNotNull(::parseDnsServerUrl)

    /**
     * Resolvers ordered for cores that address one server per lookup (or
     * query them serially), where a dead first pick means a dead node:
     * 1. IP-literal servers first — a hostname has to be bootstrapped through
     *    the local resolver before the server is even reachable, and a
     *    provider's DNS hostname is exactly what gets poisoned or blocked when
     *    an airport comes under pressure;
     * 2. encrypted transports (DoH / DoT / DoQ) ahead of plain UDP/TCP within
     *    the same class — tamper-proof answers.
     *
     * Ties keep subscription order. mihomo, which races every entry, keeps
     * the original order instead.
     */
    fun rankedSpecs(): List<DnsServerSpec> =
        specs().sortedWith(
            compareBy<DnsServerSpec>({ !it.hostIsIp }, { it.transport == DnsTransport.UDP || it.transport == DnsTransport.TCP }),
        )

    /** The resolver cores with single-server resolution should use. */
    fun preferredSpec(): DnsServerSpec? = rankedSpecs().firstOrNull()

    companion object {
        /** Null when nothing usable survives validation. */
        fun of(nameservers: List<String>, host: String?): ServerDns? {
            val usable = nameservers.filter { parseDnsServerUrl(it) != null }
            val pinned = host?.trim()?.takeIf(::isIpLiteral)
            return if (pinned == null && usable.isEmpty()) null else ServerDns(usable, pinned)
        }
    }
}

private val IPV4_LITERAL = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
private val IPV6_CHARS = "0123456789abcdefABCDEF:."

/**
 * Whether [host] is an IP literal (optionally bracketed IPv6) — nothing to
 * resolve, so server-DNS hints never apply to it. Charset-guarded before the
 * literal parse: `InetAddress.getByName` would otherwise run the resolver.
 */
fun isIpLiteral(host: String): Boolean {
    val trimmed = host.trim()
    val bare = if (trimmed.startsWith("[")) {
        if (!trimmed.endsWith("]")) return false
        trimmed.substring(1, trimmed.length - 1)
    } else {
        trimmed
    }
    IPV4_LITERAL.matchEntire(bare)?.let { match ->
        return match.groupValues.drop(1).all { it.toInt() in 0..255 }
    }
    if (!bare.contains(':') || bare.any { it !in IPV6_CHARS }) return false
    return runCatching { java.net.InetAddress.getByName(bare) }.isSuccess
}

/**
 * Parse one DNS server URL in mihomo's nameserver grammar.
 *
 * Accepted shapes: `host[:port]` (UDP), and `udp://` / `tcp://` / `tls://`
 * (also `tcp+tls://`) / `quic://` / `https://` / `h3://` over
 * `host[:port][/path]`. A trailing `#proxy` (the adapter mihomo would send
 * the query through) is dropped: resolving a node's server bootstraps that
 * node, so it can ever only be dialed direct. Everything else — `system`,
 * `dhcp://`, `rcode://`, other schemes, garbage — yields null.
 */
fun parseDnsServerUrl(raw: String): DnsServerSpec? {
    val body = raw.substringBefore('#').trim()
    if (body.isEmpty()) return null
    // mihomo's `system` keyword names the OS resolver, not a host.
    if (body.equals("system", ignoreCase = true)) return null
    val transport: DnsTransport
    var rest: String
    val schemeEnd = body.indexOf("://")
    if (schemeEnd >= 0) {
        rest = body.substring(schemeEnd + 3)
        transport = when (body.substring(0, schemeEnd).lowercase()) {
            "udp" -> DnsTransport.UDP
            "tcp" -> DnsTransport.TCP
            "tls", "tcp+tls" -> DnsTransport.TLS
            "quic" -> DnsTransport.QUIC
            "https" -> DnsTransport.HTTPS
            // DoH over HTTP/3: served by the same URL over plain HTTPS
            // everywhere DoH3 isn't a distinct server type.
            "h3" -> DnsTransport.HTTPS
            else -> return null
        }
    } else {
        transport = DnsTransport.UDP
        rest = body
    }
    var authority = rest
    var path: String? = null
    if (transport == DnsTransport.HTTPS) {
        val at = rest.indexOfFirst { it == '/' || it == '?' }
        if (at >= 0) {
            authority = rest.substring(0, at)
            path = rest.substring(at)
        }
    }
    if (path != null) {
        if (path.startsWith("?")) path = "/$path"
        // A path is a URL path, never a sentence
        if (path.substring(1).any { it.isWhitespace() }) return null
    }
    val (host, port) = splitHostPort(authority) ?: return null
    if (!isValidResolverHost(host)) return null
    return DnsServerSpec(transport, host, port, path)
}

private fun splitHostPort(authority: String): Pair<String, Int?>? {
    if (authority.startsWith("[")) {
        // `[ipv6]` / `[ipv6]:port`
        val end = authority.indexOf(']')
        if (end < 0) return null
        val host = authority.substring(1, end)
        if (!host.contains(':') || !isIpLiteral(host)) return null
        val tail = authority.substring(end + 1)
        if (tail.isEmpty()) return host to null
        if (!tail.startsWith(":")) return null
        // A port that is present but unusable rejects the whole entry —
        // it must not silently fall back to the default port.
        return host to (parsePort(tail.substring(1)) ?: return null)
    }
    val colon = authority.lastIndexOf(':')
    // `host:port`; a second colon means a bare IPv6 address instead.
    return if (colon >= 0 && !authority.substring(0, colon).contains(':') && colon < authority.length - 1) {
        authority.substring(0, colon) to (parsePort(authority.substring(colon + 1)) ?: return null)
    } else {
        authority to null
    }
}

private fun parsePort(text: String): Int? = text.toIntOrNull()?.takeIf { it in 1..65535 }

private fun isValidResolverHost(host: String): Boolean =
    host.isNotEmpty() && host.length <= 253 &&
        (isIpLiteral(host) || host.all { it.code < 128 && (it.isLetterOrDigit() || it == '-' || it == '.' || it == '_') })
